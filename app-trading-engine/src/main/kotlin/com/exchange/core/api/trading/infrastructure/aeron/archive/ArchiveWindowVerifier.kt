package com.exchange.core.api.trading.infrastructure.aeron.archive

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.recording.archiveReplayTransferThrough
import io.aeron.Aeron
import io.aeron.archive.client.AeronArchive
import io.aeron.archive.status.RecordingPos
import io.aeron.logbuffer.FrameDescriptor
import org.agrona.concurrent.status.CountersReader

internal class ArchiveWindowVerifier(
    private val clusterId: Int,
    private val selector: ArchiveLeaderSelector,
    private val catalog: ArchiveRecordingCatalog,
    private val channel: ArchiveReplayChannel,
    private val replayReuse: ArchiveReplayReuseMetrics?,
    private val timer: ArchiveReplayTimer,
) {
    fun resolve(
        leader: ArchiveLeader,
        client: AeronArchive,
        from: Long,
        throughPosition: Long,
        lookahead: Boolean,
    ): ArchiveReplayWindow {
        val recordingLog = timer.time(ArchiveReplayStage.RECORDING_LOG) { catalog.readRecordingLog(leader, client) }
        val recordingId = recordingLog.id
        val recordingSessionId = timer.time(ArchiveReplayStage.CATALOG_IDENTITY) { catalog.recordingSession(client, recordingId) }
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
                timer.time(ArchiveReplayStage.RECORDED_POSITION_RPC) { client.getMaxRecordedPosition(recordingId) },
            )
        val durableThrough = minOf(leader.position, recorded)
        val bound = minOf(durableThrough, throughPosition)
        check(bound >= from) { "새 Archive가 이전 읽기 범위까지 기록하지 않았습니다" }
        require(bound % FrameDescriptor.FRAME_ALIGNMENT == 0L) { "Archive 끝 위치가 정렬되지 않았습니다" }

        val transferThrough = if (lookahead) archiveReplayTransferThrough(bound, leader.applied, durableThrough) else bound
        require(transferThrough % FrameDescriptor.FRAME_ALIGNMENT == 0L) { "Archive 전송 끝 위치가 정렬되지 않았습니다" }
        channel.restrictTo(transferThrough)
        val identity =
            ReplayIdentity(
                leader.connection.member.memberId,
                leader.term,
                recordingId,
                recordingSessionId,
                counterId,
                counterRegistration,
            )
        return ArchiveReplayWindow(identity, from, bound, transferThrough, recordingLog.recheckBoundary)
    }

    fun verifyOverlap(
        client: AeronArchive,
        leader: ArchiveLeader,
        previous: ArchiveFrontier?,
        window: ArchiveReplayWindow,
        reopened: Boolean,
    ) {
        if (previous == null || !window.requiresOverlap(previous, leader, reopened, replayReuse != null)) return

        channel.closeActiveReplay()
        val boundary = previous.boundary
        val overlap =
            channel.replay(
                client,
                window.identity.recordingId,
                boundary.start,
                window.from,
                verifyTerms = false,
            ) { }
        require(overlap != null && sameFrame(overlap, boundary)) { "Archive의 겹친 범위가 다릅니다" }
        if (window.recheckBoundary) replayReuse?.recordingLogOverlapChecks?.increment()
    }

    fun verifyAfterReplay(
        leader: ArchiveLeader,
        window: ArchiveReplayWindow,
        lookahead: Boolean,
    ) {
        val reader = leader.aeron.countersReader()
        val identity = window.identity
        val counterId = identity.recordingCounterId
        val recordingId = identity.recordingId
        val recordingSessionId = identity.recordingSessionId
        val counterRegistration = identity.recordingCounterRegistration
        val bound = window.bound
        timer.time(ArchiveReplayStage.FINAL_CHECK) {
            val verified = selector.findLeader(leader.connection)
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
            if (lookahead && channel.activeReplay != null) {
                channel.restrictTo(minOf(checkNotNull(verified).position, reader.getCounterValue(counterId)))
            }
        }
    }

    private fun sameFrame(
        current: ArchiveFrameBoundary,
        prior: ArchiveFrameBoundary,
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
}
