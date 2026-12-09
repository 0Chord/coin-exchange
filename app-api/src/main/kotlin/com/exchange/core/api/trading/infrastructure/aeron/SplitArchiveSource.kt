package com.exchange.core.api.trading.infrastructure.aeron

import io.aeron.Aeron
import io.aeron.AeronCounters
import io.aeron.CncFileDescriptor
import io.aeron.Counter
import io.aeron.Image
import io.aeron.Subscription
import io.aeron.archive.client.AeronArchive
import io.aeron.archive.client.ArchiveException
import io.aeron.archive.status.RecordingPos
import io.aeron.cluster.ConsensusModule
import io.aeron.cluster.ElectionState
import io.aeron.cluster.RecordingLog
import io.aeron.cluster.client.ClusterException
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusterCounters
import io.aeron.driver.Configuration
import io.aeron.exceptions.AeronException
import io.aeron.logbuffer.FrameDescriptor
import io.aeron.logbuffer.LogBufferDescriptor
import org.agrona.concurrent.status.CountersReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.LongAdder

internal const val SPLIT_ARCHIVE_APPLIED_TYPE_ID = 4_059
internal const val SPLIT_QUERY_REPLAY_STREAM_ID = 19_999
internal const val SPLIT_QUERY_REPLAY_ALIAS_PREFIX = "split-query-replay-"
internal const val SPLIT_ARCHIVE_READ_TIMEOUT_MS = 3_000L
private const val ARCHIVE_REPLAY_LOOKAHEAD_BYTES = 256 * 1024L

internal fun archiveReplayTransferThrough(
    consumedThrough: Long,
    appliedThrough: Long,
    durableThrough: Long,
): Long =
    if (appliedThrough > consumedThrough && appliedThrough <= durableThrough &&
        appliedThrough - consumedThrough <= ARCHIVE_REPLAY_LOOKAHEAD_BYTES
    ) {
        appliedThrough
    } else {
        consumedThrough
    }

internal fun splitArchiveAppliedLabel(
    clusterId: Int,
    memberId: Int,
    topologySha256: String,
): String = "split archive applied $clusterId $memberId $topologySha256"

/** 과거 읽기와 이어지지 않는 것으로 확인한 확정 기록이다. */
internal class SplitArchiveContinuityException(
    message: String,
) : IllegalStateException(message)

internal class SplitArchiveLeaderUnavailableException : IllegalStateException("확정된 Archive 리더가 한 명이어야 합니다")

internal data class SplitArchiveRead(
    val position: Long,
    val caughtUp: Boolean,
    val leadershipTermId: Long? = null,
    val livePosition: Long = position,
)

internal fun interface SplitArchiveSource : AutoCloseable {
    fun read(
        afterPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead

    fun readThrough(
        afterPosition: Long,
        throughPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead = error("이 Archive 원본은 끝 위치를 제한할 수 없습니다")

    override fun close() = Unit
}

internal data class SplitArchiveMember(
    val memberId: Int,
    val driverDirectory: String,
    val clusterDirectory: Path,
) {
    init {
        require(memberId >= 0 && driverDirectory.isNotBlank())
        require(Path.of(driverDirectory).isAbsolute && clusterDirectory.isAbsolute)
    }
}

internal enum class ArchiveReplayStage(
    val field: String,
) {
    LEADER_LOOKUP("leaderLookup"),
    ARCHIVE_CLIENT("archiveClient"),
    RECORDING_LOG("recordingLog"),
    CATALOG_IDENTITY("catalogIdentity"),
    RECORDED_POSITION_RPC("recordedPositionRpc"),
    REPLAY_SPACE("replaySpace"),
    REPLAY_SUBSCRIBE("replaySubscribe"),
    REPLAY_START("replayStart"),
    REPLAY_JOIN("replayJoin"),
    REPLAY_POLL("replayPoll"),
    REPLAY_POLL_WAIT("replayPollWait"),
    REPLAY_STOP("replayStop"),
    FINAL_CHECK("finalCheck"),
}

/** Verified Archive replay diagnostics and fallback state for one source. */
internal class ArchiveReplayReuseMetrics(
    val reuseRecordingLog: Boolean = false,
) {
    val replayStarts = LongAdder()
    val reusedPages = LongAdder()
    val boundaryReopens = LongAdder()
    val transportReconnects = LongAdder()
    val verifiedPages = LongAdder()
    val verifiedApplicationFrames = LongAdder()
    val verifiedPayloadBytes = LongAdder()
    val verifiedLogSpanBytes = LongAdder()
    val recordingLogHandleReusedPages = LongAdder()
    val recordingLogFreshFallbacks = LongAdder()
    val recordingLogOverlapChecks = LongAdder()
    val lookaheadOfferedPages = LongAdder()
    val lookaheadOfferedWindowBytes = LongAdder()
    val previouslyOfferedBytesConsumed = LongAdder()

    @Volatile var fallbackReason: String? = null

    fun snapshot(): Map<String, Any?> =
        mapOf(
            "replayStarts" to replayStarts.sum(),
            "reusedPages" to reusedPages.sum(),
            "boundaryReopens" to boundaryReopens.sum(),
            "transportReconnects" to transportReconnects.sum(),
            "verifiedPages" to verifiedPages.sum(),
            "verifiedApplicationFrames" to verifiedApplicationFrames.sum(),
            "verifiedPayloadBytes" to verifiedPayloadBytes.sum(),
            "verifiedLogSpanBytes" to verifiedLogSpanBytes.sum(),
            "recordingLogHandleReusedPages" to recordingLogHandleReusedPages.sum(),
            "recordingLogFreshFallbacks" to recordingLogFreshFallbacks.sum(),
            "recordingLogOverlapChecks" to recordingLogOverlapChecks.sum(),
            "lookaheadOfferedPages" to lookaheadOfferedPages.sum(),
            "lookaheadOfferedWindowBytes" to lookaheadOfferedWindowBytes.sum(),
            "previouslyOfferedBytesConsumed" to previouslyOfferedBytesConsumed.sum(),
            "fallbackReason" to fallbackReason,
        )
}

/** 같은 호스트의 노드에서 과반 커밋·서비스 적용·Archive 기록이 확인된 로그만 재생한다. */
internal class AeronSplitArchiveSource(
    members: List<SplitArchiveMember>,
    private val clusterId: Int,
    private val topologySha256: String,
    private val timeoutMs: Long = SPLIT_ARCHIVE_READ_TIMEOUT_MS,
    private val targetReplayBytes: Long = TARGET_REPLAY_BYTES,
    private val protectedThrough: (() -> Long?)? = null,
    private val replayReuse: ArchiveReplayReuseMetrics? = null,
    private val recordReplayStage: ((ArchiveReplayStage, Long) -> Unit)? = null,
) : SplitArchiveSource {
    private class Connection(
        val member: SplitArchiveMember,
    ) {
        var failed = AtomicBoolean()
        var aeron: Aeron? = null
        var retryAt = 0L
        var appliedCounterId = CountersReader.NULL_COUNTER_ID
        var appliedCounterRegistration = Aeron.NULL_VALUE.toLong()
    }

    private data class Leader(
        val connection: Connection,
        val aeron: Aeron,
        val term: Long,
        val applied: Long,
        val committed: Long,
    ) {
        val position: Long get() = minOf(applied, committed)
    }

    private data class FrameBoundary(
        val start: Long,
        val frame: RecordedClusterFrame,
        val controlBytes: ByteArray?,
    )

    private data class Frontier(
        val leaderMemberId: Int,
        val leaderTerm: Long,
        val recordingId: Long,
        val recordingSessionId: Int,
        val recordingCounterId: Int,
        val recordingCounterRegistration: Long,
        val aeron: Aeron,
        val boundary: FrameBoundary,
    )

    private data class ReplayIdentity(
        val memberId: Int,
        val term: Long,
        val recordingId: Long,
        val recordingSessionId: Int,
        val recordingCounterId: Int,
        val recordingCounterRegistration: Long,
    )

    private class ActiveReplay(
        val identity: ReplayIdentity,
        val subscription: Subscription,
        val limit: Counter,
        val id: Long,
        val image: Image,
        var consumeThrough: Long,
        var transferThrough: Long,
    )

    private data class OpenRecordingLog(
        val client: AeronArchive,
        val memberId: Int,
        val term: Long,
        val fileKey: Any,
        val log: RecordingLog,
    )

    private data class RecordingLogRead(
        val id: Long,
        val recheckBoundary: Boolean = false,
    )

    private val connections = members.map(::Connection)
    private var activeReplay: ActiveReplay? = null
    private var frontier: Frontier? = null
    private var archive: AeronArchive? = null
    private var archiveAeron: Aeron? = null
    private var openRecordingLog: OpenRecordingLog? = null

    init {
        require(members.isNotEmpty() && members.map { it.memberId }.distinct().size == members.size)
        require(members.map { it.driverDirectory }.distinct().size == members.size)
        require(members.map { it.clusterDirectory }.distinct().size == members.size)
        require(clusterId >= 0 && topologySha256.length == 64 && timeoutMs in 1..60_000)
        require(targetReplayBytes in 256 * 1024L..TARGET_REPLAY_BYTES && targetReplayBytes % FrameDescriptor.FRAME_ALIGNMENT == 0L)
    }

    override fun read(
        afterPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead {
        val limit =
            if (protectedThrough == null) {
                Long.MAX_VALUE
            } else {
                checkNotNull(protectedThrough()) {
                    "검증된 외부 Archive 위치가 없습니다"
                }
            }
        return readThrough(afterPosition, limit, consume)
    }

    override fun readThrough(
        afterPosition: Long,
        throughPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead = readThrough(afterPosition, throughPosition, lookahead = false, consume = consume)

    fun readThroughWithLookahead(
        afterPosition: Long,
        throughPosition: Long,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead {
        check(replayReuse != null && protectedThrough == null)
        return readThrough(afterPosition, throughPosition, lookahead = true, consume = consume)
    }

    private fun readThrough(
        afterPosition: Long,
        throughPosition: Long,
        lookahead: Boolean,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead {
        require(throughPosition >= afterPosition) { "외부 보존 범위가 이전 재생 위치보다 앞서야 합니다" }
        if (afterPosition == 0L) {
            closeActiveReplay()
            closeRecordingLog()
            frontier = null
        }
        val previous = frontier
        require(afterPosition == (previous?.boundary?.frame?.position ?: 0L)) { "Archive 재생 시작 위치를 이어갈 수 없습니다" }

        return readFromLeader(previous, afterPosition, throughPosition, lookahead, consume)
    }

    private fun readFromLeader(
        previous: Frontier?,
        afterPosition: Long,
        throughPosition: Long,
        lookahead: Boolean,
        consume: (RecordedApplicationFrame) -> Unit,
        canReconnect: Boolean = true,
    ): SplitArchiveRead {
        val leader = time(ArchiveReplayStage.LEADER_LOOKUP) { selectLeader() }
        openRecordingLog?.let { opened ->
            if (opened.memberId != leader.connection.member.memberId || opened.term != leader.term || archiveAeron !== leader.aeron) {
                closeRecordingLog()
            }
        }
        if (previous != null && leader.term < previous.leaderTerm) {
            throw SplitArchiveContinuityException("Archive 리더 임기가 이전 읽기보다 오래됐습니다")
        }
        if (leader.position < afterPosition) error("리더가 이전 Archive 재생 위치까지 적용하지 않았습니다")
        val requestedEnd = minOf(leader.position, throughPosition)
        if (requestedEnd == afterPosition &&
            (
                previous == null || (
                    previous.leaderMemberId == leader.connection.member.memberId && previous.leaderTerm == leader.term &&
                        previous.aeron === leader.aeron && archiveAeron === leader.aeron
                )
            )
        ) {
            // An unchanged ring head can leave earlier verified bytes queued in the IPC image.
            val maxTransfer = if (lookahead) leader.position else requestedEnd
            if (activeReplay?.let { maxTransfer < it.transferThrough } == true) closeActiveReplay()
            val caughtUp = afterPosition > 0L && (throughPosition == Long.MAX_VALUE || afterPosition == throughPosition)
            return SplitArchiveRead(afterPosition, caughtUp, leader.term, leader.position)
        }

        return try {
            val reopened = archive == null || archiveAeron !== leader.aeron
            val client = time(ArchiveReplayStage.ARCHIVE_CLIENT) { archive(leader.aeron) }
            readCommitted(leader, client, previous, afterPosition, throughPosition, reopened, lookahead, consume)
        } catch (failure: Exception) {
            // 프레임을 적용하는 중 난 예외는 readCommitted가 IllegalArgumentException으로 전달한다.
            val disconnected = lostReaderConnection(leader, failure)
            try {
                if (disconnected && leader.connection.aeron === leader.aeron) {
                    // 응답 채널이 닫히면 종료 중인 Aeron 클라이언트까지 교체한다.
                    leader.connection.retryAt = System.nanoTime()
                    closeConnection(leader.connection)
                } else {
                    closeArchive()
                }
            } catch (cleanup: Exception) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
                if (cleanup is InterruptedException) Thread.currentThread().interrupt()
                if (!disconnected || Thread.currentThread().isInterrupted) throw failure
            }
            if (canReconnect && disconnected && !Thread.currentThread().isInterrupted) {
                // 확정 위치의 상태를 유지하고, 연결을 다시 열어 겹치는 끝 프레임부터 확인한다.
                try {
                    return readFromLeader(previous, afterPosition, throughPosition, lookahead, consume, canReconnect = false)
                        .also { replayReuse?.transportReconnects?.increment() }
                } catch (retry: Exception) {
                    if (retry !== failure) retry.addSuppressed(failure)
                    throw retry
                }
            }
            throw failure
        }
    }

    private fun lostReaderConnection(
        leader: Leader,
        failure: Exception,
    ): Boolean {
        if (failure !is AeronException) return false
        if (failure is ArchiveException && failure.errorCode() != ArchiveException.GENERIC) return false
        if (leader.aeron.isClosed || leader.connection.failed.get()) return true
        if (failure is ArchiveException) {
            return archive?.let {
                it.state() == AeronArchive.State.DISCONNECTED ||
                    !it.controlResponsePoller().subscription().isConnected ||
                    it.archiveProxy().publication().isClosed
            } == true
        }
        // Aeron 1.53.3은 클라이언트 종료를 isClosed 갱신보다 먼저 알릴 수 있다.
        return failure.message == "ERROR - Aeron client is terminating" || failure.message == "ERROR - Aeron client is closed"
    }

    private fun readCommitted(
        leader: Leader,
        client: AeronArchive,
        previous: Frontier?,
        from: Long,
        throughPosition: Long,
        reopened: Boolean,
        lookahead: Boolean,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead {
        val recordingLog = time(ArchiveReplayStage.RECORDING_LOG) { readRecordingLog(leader, client) }
        val recordingId = recordingLog.id
        val recordingSessionId = time(ArchiveReplayStage.CATALOG_IDENTITY) { recordingSession(client, recordingId) }
        val reader = leader.aeron.countersReader()
        val counterId = RecordingPos.findCounterIdByRecording(reader, recordingId, clusterId.toLong())
        check(
            counterId != CountersReader.NULL_COUNTER_ID &&
                counterId == RecordingPos.findCounterIdBySession(reader, recordingSessionId, clusterId.toLong()),
        ) { "활성 Archive 세션과 recording.log의 기록이 일치하지 않습니다" }
        val counterRegistration = if (replayReuse == null) Aeron.NULL_VALUE.toLong() else reader.getCounterRegistrationId(counterId)
        val recorded =
            minOf(
                reader.getCounterValue(counterId),
                time(ArchiveReplayStage.RECORDED_POSITION_RPC) { client.getMaxRecordedPosition(recordingId) },
            )
        val durableThrough = minOf(leader.position, recorded)
        val bound = minOf(durableThrough, throughPosition)
        check(bound >= from) { "새 Archive가 이전 읽기 범위까지 기록하지 않았습니다" }
        require(bound % FrameDescriptor.FRAME_ALIGNMENT == 0L) { "Archive 끝 위치가 정렬되지 않았습니다" }
        // 프레임을 다 적용한 위치만 전송 끝으로 쓴다. 바이트 한도로 프레임을 자르면 Archive가 멈출 수 있다.
        val transferThrough = if (lookahead) archiveReplayTransferThrough(bound, leader.applied, durableThrough) else bound
        require(transferThrough % FrameDescriptor.FRAME_ALIGNMENT == 0L) { "Archive 전송 끝 위치가 정렬되지 않았습니다" }
        if (activeReplay?.let { transferThrough < it.transferThrough } == true) closeActiveReplay()

        val previousBoundary = previous?.boundary
        if (previous != null &&
            (
                reopened || recordingLog.recheckBoundary || previous.leaderMemberId != leader.connection.member.memberId ||
                    previous.leaderTerm != leader.term ||
                    previous.recordingId != recordingId || previous.aeron !== leader.aeron ||
                    (
                        replayReuse != null && (
                            previous.recordingSessionId != recordingSessionId || previous.recordingCounterId != counterId ||
                                previous.recordingCounterRegistration != counterRegistration
                        )
                    )
            )
        ) {
            closeActiveReplay()
            checkNotNull(previousBoundary)
            val overlap =
                replay(client, recordingId, previousBoundary.start, from, verifyTerms = false) { }
            require(overlap != null && sameFrame(overlap, previousBoundary)) { "Archive의 겹친 범위가 다릅니다" }
            if (recordingLog.recheckBoundary) replayReuse?.recordingLogOverlapChecks?.increment()
        }

        val previousReplay = if (lookahead) activeReplay else null
        val previousConsume = previousReplay?.consumeThrough ?: from
        val previousTransfer = previousReplay?.transferThrough ?: from
        val frames = ArrayList<RecordedApplicationFrame>()
        var followed = false
        val next =
            if (bound == from) {
                null
            } else {
                val reusable =
                    if (replayReuse != null && replayReuse.fallbackReason == null) {
                        ReplayIdentity(
                            leader.connection.member.memberId,
                            leader.term,
                            recordingId,
                            recordingSessionId,
                            counterId,
                            counterRegistration,
                        )
                    } else {
                        null
                    }
                val initialTerm = previousBoundary?.frame?.leadershipTermId

                fun collect(frame: RecordedClusterFrame) {
                    if (frame is RecordedApplicationFrame) frames.add(frame)
                }

                if (reusable == null) {
                    replay(client, recordingId, from, bound, initialTerm = initialTerm, onFrame = ::collect)
                } else {
                    try {
                        replay(
                            client,
                            recordingId,
                            from,
                            bound,
                            initialTerm = initialTerm,
                            reusable = reusable,
                            transferThrough = transferThrough,
                            onFrame = ::collect,
                        ).also { followed = true }
                    } catch (failure: Exception) {
                        if (failure is InterruptedException) Thread.currentThread().interrupt()
                        if (Thread.currentThread().isInterrupted || lostReaderConnection(leader, failure)) throw failure
                        replayReuse?.fallbackReason = failure.message ?: failure.javaClass.simpleName
                        // The page only accumulated raw frames. No projection callback has run yet.
                        try {
                            closeActiveReplay()
                        } catch (cleanup: Exception) {
                            if (cleanup is InterruptedException) Thread.currentThread().interrupt()
                            if (cleanup !== failure) failure.addSuppressed(cleanup)
                            throw failure
                        }
                        frames.clear()
                        try {
                            replay(client, recordingId, from, bound, initialTerm = initialTerm, onFrame = ::collect)
                        } catch (retry: Exception) {
                            if (retry !== failure) retry.addSuppressed(failure)
                            throw retry
                        }
                    }
                }
            }
        time(ArchiveReplayStage.FINAL_CHECK) {
            val verified = findLeader(leader.connection)
            check(
                verified?.term == leader.term && verified.aeron === leader.aeron && verified.position >= bound &&
                    RecordingPos.isActive(reader, counterId, recordingId) &&
                    (
                        replayReuse == null || (
                            reader.getCounterRegistrationId(counterId) == counterRegistration &&
                                counterId == RecordingPos.findCounterIdBySession(reader, recordingSessionId, clusterId.toLong())
                        )
                    ),
            ) { "읽는 동안 Archive 리더 또는 기록이 바뀌었습니다" }
            if (lookahead) {
                activeReplay?.let { replay ->
                    val verifiedThrough = minOf(checkNotNull(verified).position, reader.getCounterValue(counterId))
                    if (replay.transferThrough > verifiedThrough) closeActiveReplay()
                }
            }
        }
        if (followed) {
            val metrics = checkNotNull(replayReuse)
            metrics.verifiedPages.increment()
            metrics.verifiedApplicationFrames.add(frames.size.toLong())
            metrics.verifiedPayloadBytes.add(frames.sumOf { it.bytes.size.toLong() })
            val consumedThrough = next?.frame?.position ?: from
            metrics.verifiedLogSpanBytes.add(consumedThrough - from)
            if (lookahead && transferThrough > bound) {
                metrics.lookaheadOfferedPages.increment()
                metrics.lookaheadOfferedWindowBytes.add(transferThrough - bound)
            }
            if (previousReplay != null && activeReplay === previousReplay) {
                val used = minOf(consumedThrough, previousTransfer) - maxOf(from, previousConsume)
                if (used > 0L) metrics.previouslyOfferedBytesConsumed.add(used)
            }
        }
        val boundary = next ?: previousBoundary
        if (boundary != null) {
            for (frame in frames) {
                try {
                    consume(frame)
                } catch (failure: Exception) {
                    // 일부 상태를 적용한 뒤에는 같은 위치를 재시도할 수 없다.
                    throw IllegalArgumentException("Archive 위치 ${frame.position} 반영 실패", failure)
                }
            }
            frontier =
                Frontier(
                    leader.connection.member.memberId,
                    leader.term,
                    recordingId,
                    recordingSessionId,
                    counterId,
                    counterRegistration,
                    leader.aeron,
                    boundary,
                )
        }
        val position = boundary?.frame?.position ?: from
        val target = if (throughPosition == Long.MAX_VALUE) leader.position else throughPosition
        return SplitArchiveRead(position, position == target && position > 0L, leader.term, leader.position)
    }

    private fun selectLeader(): Leader {
        val leaders = connections.mapNotNull(::findLeader)
        if (leaders.size != 1) throw SplitArchiveLeaderUnavailableException()
        return leaders.single()
    }

    private fun findLeader(connection: Connection): Leader? {
        val aeron = aeron(connection) ?: return null
        val reader = aeron.countersReader()

        fun value(type: Int): Long? {
            val id = ClusterCounters.find(reader, type, clusterId)
            return if (id == CountersReader.NULL_COUNTER_ID) null else reader.getCounterValue(id)
        }

        if (value(AeronCounters.CLUSTER_NODE_ROLE_TYPE_ID) !=
            Cluster.Role.LEADER
                .code()
                .toLong() ||
            value(AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID) != ElectionState.CLOSED.code().toLong()
        ) {
            return null
        }
        val term = value(AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID) ?: return null
        val committed = value(AeronCounters.CLUSTER_COMMIT_POSITION_TYPE_ID) ?: return null
        val appliedCounterId = appliedCounterId(connection, reader)
        if (appliedCounterId == CountersReader.NULL_COUNTER_ID) return null
        val applied = reader.getCounterValue(appliedCounterId)
        if (minOf(term, committed, applied) < 0L || value(AeronCounters.CLUSTER_LEADERSHIP_TERM_ID_TYPE_ID) != term ||
            value(AeronCounters.CLUSTER_ELECTION_STATE_TYPE_ID) != ElectionState.CLOSED.code().toLong() ||
            value(AeronCounters.CLUSTER_NODE_ROLE_TYPE_ID) !=
            Cluster.Role.LEADER
                .code()
                .toLong()
        ) {
            return null
        }
        return Leader(connection, aeron, term, applied, committed)
    }

    private fun appliedCounterId(
        connection: Connection,
        reader: CountersReader,
    ): Int {
        val cached = connection.appliedCounterId
        if (cached != CountersReader.NULL_COUNTER_ID && reader.getCounterState(cached) == CountersReader.RECORD_ALLOCATED &&
            reader.getCounterTypeId(cached) == SPLIT_ARCHIVE_APPLIED_TYPE_ID &&
            reader.getCounterRegistrationId(cached) == connection.appliedCounterRegistration
        ) {
            return cached
        }
        val appliedLabel = splitArchiveAppliedLabel(clusterId, connection.member.memberId, topologySha256)
        var appliedCounterId = CountersReader.NULL_COUNTER_ID
        reader.forEach { id, typeId, _, label ->
            if (typeId == SPLIT_ARCHIVE_APPLIED_TYPE_ID && label == appliedLabel) {
                check(appliedCounterId == CountersReader.NULL_COUNTER_ID) { "Archive 적용 위치 counter가 여러 개입니다" }
                appliedCounterId = id
            }
        }
        connection.appliedCounterId = appliedCounterId
        if (appliedCounterId != CountersReader.NULL_COUNTER_ID) {
            connection.appliedCounterRegistration = reader.getCounterRegistrationId(appliedCounterId)
        }
        return appliedCounterId
    }

    private fun aeron(connection: Connection): Aeron? {
        connection.aeron?.let { existing ->
            if (!existing.isClosed && !connection.failed.get()) return existing
            closeConnection(connection)
        }
        val now = System.nanoTime()
        if (now - connection.retryAt < 0L) return null
        if (!Files.isRegularFile(Path.of(connection.member.driverDirectory).resolve(CncFileDescriptor.CNC_FILE))) return null
        connection.retryAt = now + TimeUnit.MILLISECONDS.toNanos(250)
        val failed = AtomicBoolean()
        connection.failed = failed
        return try {
            Aeron
                .connect(
                    Aeron
                        .Context()
                        .aeronDirectoryName(connection.member.driverDirectory)
                        .driverTimeoutMs(minOf(timeoutMs, 1_000))
                        .errorHandler { failed.set(true) },
                ).also { connection.aeron = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun archive(aeron: Aeron): AeronArchive {
        if (archiveAeron !== aeron) closeArchive()
        archive?.let { return it }
        val opened =
            AeronArchive.connect(
                AeronArchive
                    .Context()
                    .aeron(aeron)
                    .ownsAeronClient(false)
                    .controlRequestChannel("aeron:ipc")
                    .controlResponseChannel("aeron:ipc")
                    .messageTimeoutNs(TimeUnit.MILLISECONDS.toNanos(timeoutMs)),
            )
        archive = opened
        archiveAeron = aeron
        require(opened.archiveId() == clusterId.toLong()) { "다른 클러스터 Archive입니다" }
        return opened
    }

    private fun readRecordingLog(
        leader: Leader,
        client: AeronArchive,
    ): RecordingLogRead {
        val directory = leader.connection.member.clusterDirectory
        val path = directory.resolve(RecordingLog.RECORDING_LOG_FILE_NAME)
        val metrics = replayReuse
        if (metrics?.reuseRecordingLog != true || metrics.fallbackReason != null) {
            closeRecordingLog()
            return RecordingLogRead(freshRecordingId(directory, path, leader.term))
        }

        val existing = openRecordingLog
        val sameGeneration =
            existing != null && existing.client === client &&
                existing.memberId == leader.connection.member.memberId && existing.term == leader.term
        val key = recordingLogKey(path)
        if (sameGeneration && key == existing.fileKey) {
            // 파일 핸들과 버퍼만 재사용하고 각 페이지에서 임기 기록을 다시 읽는다.
            val reloaded =
                try {
                    existing.log.reload()
                    true
                } catch (_: ClusterException) {
                    // 기존 핸들에 남은 녹화 ID를 버리고 새 파일 읽기와 경계 대조를 적용한다.
                    false
                }
            if (reloaded && recordingLogKey(path) == key) {
                val id = verifiedRecordingId(existing.log, leader.term)
                metrics.recordingLogHandleReusedPages.increment()
                return RecordingLogRead(id)
            }
            closeRecordingLog()
            metrics.recordingLogFreshFallbacks.increment()
            return RecordingLogRead(freshRecordingId(directory, path, leader.term), recheckBoundary = true)
        }

        closeRecordingLog()
        if (key != null) {
            val log = RecordingLog(directory.toFile(), false)
            try {
                if (recordingLogKey(path) == key) {
                    val id = verifiedRecordingId(log, leader.term)
                    openRecordingLog = OpenRecordingLog(client, leader.connection.member.memberId, leader.term, key, log)
                    return RecordingLogRead(id, recheckBoundary = sameGeneration)
                }
            } finally {
                if (openRecordingLog?.log !== log) log.close()
            }
        }

        metrics.recordingLogFreshFallbacks.increment()
        return RecordingLogRead(freshRecordingId(directory, path, leader.term), recheckBoundary = sameGeneration || key != null)
    }

    private fun recordingLogKey(path: Path): Any? =
        try {
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attributes.isRegularFile) attributes.fileKey() else null
        } catch (_: IOException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }

    private fun freshRecordingId(
        directory: Path,
        path: Path,
        term: Long,
    ): Long {
        check(Files.isRegularFile(path)) { "Archive recording.log가 없습니다" }
        return RecordingLog(directory.toFile(), false).use { verifiedRecordingId(it, term) }
    }

    private fun verifiedRecordingId(
        log: RecordingLog,
        term: Long,
    ): Long {
        val entries = log.entries().filter { it.type == RecordingLog.ENTRY_TYPE_TERM && it.isValid }
        check(entries.isNotEmpty() && entries.last().leadershipTermId == term) { "현재 선거 임기의 Archive 기록이 없습니다" }
        require(
            entries.first().termBaseLogPosition == 0L &&
                entries.zipWithNext().all { (before, after) ->
                    before.leadershipTermId < after.leadershipTermId && before.logPosition == after.termBaseLogPosition
                },
        ) { "Archive의 genesis나 임기별 기록 연결이 끊겼습니다" }
        return entries.map { it.recordingId }.distinct().single()
    }

    private fun closeRecordingLog() {
        val opened = openRecordingLog
        openRecordingLog = null
        opened?.log?.close()
    }

    private fun recordingSession(
        client: AeronArchive,
        recordingId: Long,
    ): Int {
        var session: Int? = null
        val listed =
            client.listRecording(recordingId) { _, _, id, _, _, start, _, _, _, _, _, sessionId, streamId, _, _, _ ->
                require(id == recordingId && start == 0L && streamId == ConsensusModule.Configuration.logStreamId()) {
                    "Archive 카탈로그의 genesis 또는 로그 스트림이 다릅니다"
                }
                session = sessionId
            }
        check(listed == 1 && client.getStartPosition(recordingId) == 0L) { "필요한 genesis Archive 범위를 읽을 수 없습니다" }
        return checkNotNull(session)
    }

    private fun replay(
        archive: AeronArchive,
        recordingId: Long,
        from: Long,
        through: Long,
        initialTerm: Long? = null,
        verifyTerms: Boolean = true,
        reusable: ReplayIdentity? = null,
        transferThrough: Long = through,
        onFrame: (RecordedClusterFrame) -> Unit,
    ): FrameBoundary? {
        val aeron = archive.context().aeron()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var last: RecordedClusterFrame? = null
        var lastControlBytes: ByteArray? = null
        val collector =
            RecordedReplayCollector(
                from,
                through,
                retainFrames = false,
                maximumMessageBytes = FrameDescriptor.computeMaxMessageLength(TradingAeronRuntime.TERM_LENGTH_BYTES),
                allowLeadershipChanges = verifyTerms,
                allowTermPadding = true,
                initialLeadershipTermId = initialTerm,
            ) { frame, buffer, offset, length, _ ->
                last = frame
                lastControlBytes =
                    if (frame is RecordedControlFrame) {
                        ByteArray(length).also { buffer.getBytes(offset, it) }
                    } else {
                        null
                    }
                onFrame(frame)
            }

        fun readPage(image: Image) {
            // Keep the finite replay's fragment quantum and target to compare the same batch formation.
            val target = if (verifyTerms) targetReplayBytes else TARGET_REPLAY_BYTES
            while (image.position() < through && collector.lastCompletedPosition - from < target) {
                val fragments = image.boundedPoll(collector::onFragment, through, 32)
                collector.failure?.let { throw IllegalArgumentException(it) }
                if (fragments == 0) {
                    if (image.isEndOfStream) {
                        throw SplitArchiveContinuityException("확정된 끝 위치보다 앞에서 Archive 재생이 종료됐습니다")
                    }
                    check(!image.isClosed) { "Archive 재생 연결이 닫혔습니다" }
                    time(ArchiveReplayStage.REPLAY_POLL_WAIT) { waitForReplay(deadline) }
                }
                check(System.nanoTime() - deadline < 0L) { "Archive 재생 시간이 초과했습니다" }
            }
        }

        if (reusable == null) {
            time(ArchiveReplayStage.REPLAY_SPACE) { waitForReplaySpace(aeron, deadline) }
            val (sessionId, replayChannel) = replayDestination(aeron)
            val subscription =
                time(ArchiveReplayStage.REPLAY_SUBSCRIBE) { aeron.addSubscription(replayChannel, SPLIT_QUERY_REPLAY_STREAM_ID) }
            subscription.use {
                val replayId =
                    time(ArchiveReplayStage.REPLAY_START) {
                        archive.startReplay(recordingId, from, through - from, replayChannel, SPLIT_QUERY_REPLAY_STREAM_ID)
                    }
                try {
                    val image = time(ArchiveReplayStage.REPLAY_JOIN) { awaitReplayImage(it, replayId, sessionId, from, deadline) }
                    time(ArchiveReplayStage.REPLAY_POLL) { readPage(image) }
                } finally {
                    stopReplay(archive, replayId)
                }
            }
        } else {
            val image = followingImage(archive, reusable, from, through, transferThrough, deadline)
            time(ArchiveReplayStage.REPLAY_POLL) { readPage(image) }
            check(image.position() <= through) { "persistent replay read exceeded the proven bound" }
            if (image.position() != collector.lastCompletedPosition) {
                // A fragment or term pad can leave the Image ahead of the last complete frame.
                // Reopen exactly at the complete boundary on the next page.
                checkNotNull(replayReuse).boundaryReopens.increment()
                closeActiveReplay()
            }
        }
        return last?.let { FrameBoundary(collector.lastCompletedStartPosition, it, lastControlBytes) }
    }

    private fun followingImage(
        client: AeronArchive,
        identity: ReplayIdentity,
        from: Long,
        consumeThrough: Long,
        transferThrough: Long,
        deadline: Long,
    ): Image {
        val metrics = checkNotNull(replayReuse)
        val existing = activeReplay
        if (existing != null) {
            if (existing.identity == identity && existing.image.position() == from &&
                !existing.image.isClosed && !existing.image.isEndOfStream && transferThrough >= existing.transferThrough
            ) {
                check(!existing.limit.isClosed)
                existing.limit.setRelease(transferThrough)
                existing.consumeThrough = consumeThrough
                existing.transferThrough = transferThrough
                metrics.reusedPages.increment()
                return existing.image
            }
            closeActiveReplay()
        }

        val aeron = client.context().aeron()
        time(ArchiveReplayStage.REPLAY_SPACE) { waitForReplaySpace(aeron, deadline) }
        val (sessionId, replayChannel) = replayDestination(aeron)
        val subscription = time(ArchiveReplayStage.REPLAY_SUBSCRIBE) { aeron.addSubscription(replayChannel, SPLIT_QUERY_REPLAY_STREAM_ID) }
        var replayId: Long? = null
        var replayCounter: Counter? = null
        try {
            val limit = aeron.addCounter(SPLIT_BENCHMARK_REPLAY_LIMIT_TYPE, "comparison replay limit")
            replayCounter = limit
            limit.setRelease(transferThrough)
            val id =
                time(ArchiveReplayStage.REPLAY_START) {
                    client.startBoundedReplay(
                        identity.recordingId,
                        from,
                        AeronArchive.REPLAY_ALL_AND_FOLLOW,
                        limit.id(),
                        replayChannel,
                        SPLIT_QUERY_REPLAY_STREAM_ID,
                    )
                }
            replayId = id
            val image = time(ArchiveReplayStage.REPLAY_JOIN) { awaitReplayImage(subscription, id, sessionId, from, deadline) }
            activeReplay = ActiveReplay(identity, subscription, limit, id, image, consumeThrough, transferThrough)
            metrics.replayStarts.increment()
            return image
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            try {
                replayCounter.use {
                    subscription.use {
                        if (!Thread.currentThread().isInterrupted) replayId?.let { stopReplay(client, it) }
                    }
                }
            } catch (cleanup: Exception) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun replayDestination(aeron: Aeron): Pair<Int, String> {
        val correlation = aeron.nextCorrelationId()
        val sessionId = correlation.toInt()
        return sessionId to "aeron:ipc?session-id=$sessionId|alias=$SPLIT_QUERY_REPLAY_ALIAS_PREFIX$correlation"
    }

    private fun waitForReplaySpace(
        aeron: Aeron,
        deadline: Long,
    ) {
        val driverFiles = Files.getFileStore(Path.of(aeron.context().aeronDirectoryName()))
        while (driverFiles.usableSpace < 2 * replayLogBytes) {
            check(System.nanoTime() - deadline < 0L) { "Archive 재생 IPC 로그 공간이 부족합니다" }
            Thread.sleep(20)
        }
    }

    private fun awaitReplayImage(
        subscription: Subscription,
        replayId: Long,
        sessionId: Int,
        from: Long,
        deadline: Long,
    ): Image {
        check(replayId.toInt() == sessionId) { "Archive 재생 세션이 요청과 다릅니다" }
        var image = subscription.imageBySessionId(sessionId)
        while (image == null) {
            waitForReplay(deadline)
            image = subscription.imageBySessionId(sessionId)
        }
        require(image.joinPosition() == from) { "재생 시작 위치가 요청과 다릅니다" }
        return image
    }

    private fun stopReplay(
        client: AeronArchive,
        replayId: Long,
    ) {
        try {
            time(ArchiveReplayStage.REPLAY_STOP) { client.stopReplay(replayId) }
        } catch (failure: ArchiveException) {
            if (failure.errorCode() != ArchiveException.UNKNOWN_REPLAY) throw failure
        }
    }

    private fun closeActiveReplay(stopServer: Boolean = true) {
        val opened = activeReplay ?: return
        activeReplay = null
        // A stop acknowledgement can arrive before the replayer stops observing this counter.
        opened.limit.use {
            opened.subscription.use {
                if (stopServer) stopReplay(checkNotNull(archive), opened.id)
            }
        }
    }

    private inline fun <T> time(
        stage: ArchiveReplayStage,
        block: () -> T,
    ): T {
        val record = recordReplayStage ?: return block()
        val started = System.nanoTime()
        return try {
            block()
        } finally {
            record(stage, System.nanoTime() - started)
        }
    }

    private fun waitForReplay(deadline: Long) {
        check(System.nanoTime() - deadline < 0L) { "Archive 재생 시간이 초과했습니다" }
        Thread.sleep(1)
    }

    private fun sameFrame(
        current: FrameBoundary,
        prior: FrameBoundary,
    ): Boolean {
        val actual = current.frame
        val previous = prior.frame
        return if (actual is RecordedApplicationFrame && previous is RecordedApplicationFrame) {
            actual.position == previous.position && actual.leadershipTermId == previous.leadershipTermId &&
                actual.clusterSessionId == previous.clusterSessionId && actual.timestamp == previous.timestamp &&
                actual.bytes.contentEquals(previous.bytes)
        } else {
            actual == previous && current.controlBytes.contentEquals(prior.controlBytes)
        }
    }

    private fun closeArchive() {
        val opened = archive
        try {
            // Retiring the control session cannot depend on an unavailable old leader answering stop.
            // Closing the sole subscriber disconnects the old replay publication.
            closeActiveReplay(stopServer = false)
        } finally {
            archive = null
            archiveAeron = null
            try {
                closeRecordingLog()
            } finally {
                opened?.close()
            }
        }
    }

    private fun closeConnection(connection: Connection) {
        val existing = connection.aeron
        connection.aeron = null
        connection.appliedCounterId = CountersReader.NULL_COUNTER_ID
        connection.appliedCounterRegistration = Aeron.NULL_VALUE.toLong()
        existing?.use { if (archiveAeron === it) closeArchive() }
    }

    override fun close() {
        try {
            closeArchive()
        } finally {
            connections.forEach { it.aeron?.close() }
        }
    }

    private companion object {
        // 한꺼번에 읽는 바이트는 제한하고, 뒤처진 원본은 IPC 재생 한 번에 더 많이 따라간다.
        const val TARGET_REPLAY_BYTES = 4 * 1_048_576L
        const val SPLIT_BENCHMARK_REPLAY_LIMIT_TYPE = 4_061
        val replayLogBytes =
            LogBufferDescriptor.computeLogLength(TradingAeronRuntime.TERM_LENGTH_BYTES, Configuration.filePageSize())
    }
}
