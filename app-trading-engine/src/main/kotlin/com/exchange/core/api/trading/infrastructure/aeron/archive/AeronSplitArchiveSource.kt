package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_ARCHIVE_READ_TIMEOUT_MS
import com.exchange.core.api.trading.infrastructure.aeron.recording.TARGET_REPLAY_BYTES
import io.aeron.Aeron
import io.aeron.archive.client.AeronArchive
import io.aeron.archive.client.ArchiveException
import io.aeron.exceptions.AeronException
import io.aeron.logbuffer.FrameDescriptor
import java.util.concurrent.TimeUnit

/** 같은 호스트의 노드에서 과반 커밋·서비스 적용·Archive 기록이 확인된 로그만 재생한다. */
class AeronSplitArchiveSource(
    members: List<SplitArchiveMember>,
    private val clusterId: Int,
    topologySha256: String,
    private val timeoutMs: Long = SPLIT_ARCHIVE_READ_TIMEOUT_MS,
    targetReplayBytes: Long = TARGET_REPLAY_BYTES,
    private val protectedThrough: (() -> Long?)? = null,
    private val replayReuse: ArchiveReplayReuseMetrics? = null,
    recordReplayStage: ((ArchiveReplayStage, Long) -> Unit)? = null,
) : SplitArchiveSource {
    private var frontier: ArchiveFrontier? = null
    private var archive: AeronArchive? = null
    private var archiveAeron: Aeron? = null
    private val timer = ArchiveReplayTimer(recordReplayStage)
    private val selector =
        ArchiveLeaderSelector(members, clusterId, topologySha256, timeoutMs) {
            if (archiveAeron === it) closeArchive()
        }
    private val catalog = ArchiveRecordingCatalog(replayReuse)
    private val channel = ArchiveReplayChannel(timeoutMs, targetReplayBytes, replayReuse, timer)
    private val verifier = ArchiveWindowVerifier(clusterId, selector, catalog, channel, replayReuse, timer)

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
            channel.closeActiveReplay()
            catalog.closeRecordingLog()
            frontier = null
        }
        val previous = frontier
        require(afterPosition == (previous?.boundary?.frame?.position ?: 0L)) { "Archive 재생 시작 위치를 이어갈 수 없습니다" }

        return readFromLeader(previous, afterPosition, throughPosition, lookahead, consume)
    }

    private fun readFromLeader(
        previous: ArchiveFrontier?,
        afterPosition: Long,
        throughPosition: Long,
        lookahead: Boolean,
        consume: (RecordedApplicationFrame) -> Unit,
        canReconnect: Boolean = true,
    ): SplitArchiveRead {
        val leader = timer.time(ArchiveReplayStage.LEADER_LOOKUP) { selector.selectLeader() }
        catalog.keepFor(leader, archiveAeron)
        if (previous != null && leader.term < previous.identity.term) {
            throw SplitArchiveContinuityException("Archive 리더 임기가 이전 읽기보다 오래됐습니다")
        }
        if (leader.position < afterPosition) error("리더가 이전 Archive 재생 위치까지 적용하지 않았습니다")
        val requestedEnd = minOf(leader.position, throughPosition)
        val sameReader = previous == null || (previous.continuesOn(leader) && archiveAeron === leader.aeron)
        if (requestedEnd == afterPosition && sameReader) {
            channel.restrictTo(if (lookahead) leader.position else requestedEnd)
            val caughtUp = afterPosition > 0L && (throughPosition == Long.MAX_VALUE || afterPosition == throughPosition)
            return SplitArchiveRead(afterPosition, caughtUp, leader.term, leader.position)
        }

        return try {
            val reopened = archive == null || archiveAeron !== leader.aeron
            val client = timer.time(ArchiveReplayStage.ARCHIVE_CLIENT) { archive(leader.aeron) }
            readCommitted(leader, client, previous, afterPosition, throughPosition, reopened, lookahead, consume)
        } catch (failure: Exception) {
            val disconnected = lostReaderConnection(leader, failure)
            try {
                if (disconnected && leader.connection.aeron === leader.aeron) {
                    leader.connection.retryAt = System.nanoTime()
                    selector.closeConnection(leader.connection)
                } else {
                    closeArchive()
                }
            } catch (cleanup: Exception) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
                if (cleanup is InterruptedException) Thread.currentThread().interrupt()
                if (!disconnected || Thread.currentThread().isInterrupted) throw failure
            }
            if (canReconnect && disconnected && !Thread.currentThread().isInterrupted) {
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
        leader: ArchiveLeader,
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

        return failure.message == "ERROR - Aeron client is terminating" || failure.message == "ERROR - Aeron client is closed"
    }

    private fun readCommitted(
        leader: ArchiveLeader,
        client: AeronArchive,
        previous: ArchiveFrontier?,
        from: Long,
        throughPosition: Long,
        reopened: Boolean,
        lookahead: Boolean,
        consume: (RecordedApplicationFrame) -> Unit,
    ): SplitArchiveRead {
        val window = verifier.resolve(leader, client, from, throughPosition, lookahead)
        verifier.verifyOverlap(client, leader, previous, window, reopened)
        val page = ArchiveReplayPage(window, previous?.boundary, lookahead, channel)
        page.collect(client, replayReuse) { lostReaderConnection(leader, it) }
        verifier.verifyAfterReplay(leader, window, lookahead)
        page.recordMetrics(replayReuse)
        val current = page.applyTo(leader, consume)
        if (current != null) frontier = current
        val position = current?.boundary?.frame?.position ?: from
        val target = if (throughPosition == Long.MAX_VALUE) leader.position else throughPosition
        return SplitArchiveRead(position, position == target && position > 0L, leader.term, leader.position)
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

    private fun closeArchive() {
        val opened = archive
        try {
            channel.closeActiveReplay(stopServer = false)
        } finally {
            archive = null
            archiveAeron = null
            try {
                catalog.closeRecordingLog()
            } finally {
                opened?.close()
            }
        }
    }

    override fun close() {
        try {
            closeArchive()
        } finally {
            selector.close()
        }
    }
}
