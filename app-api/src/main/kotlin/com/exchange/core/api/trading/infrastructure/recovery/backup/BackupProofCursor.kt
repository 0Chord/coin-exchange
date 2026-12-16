package com.exchange.core.api.trading.infrastructure.recovery.backup

import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.recovery.proof.ArchiveRecoveryProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.BackupRecordingEntry
import com.exchange.core.api.trading.infrastructure.recovery.proof.RecoveryTerm
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.SnapshotProof
import com.exchange.core.trading.request.topology.ClusterLineage
import io.aeron.archive.client.AeronArchive
import io.aeron.archive.status.RecordingPos
import io.aeron.cluster.ClusterBackup
import io.aeron.cluster.RecordingLog
import org.agrona.concurrent.status.CountersReader

/**
 * 같은 임기의 합의 스냅샷과 서비스 스냅샷을 고정하고, 직전에 게시한 범위 이후의 로그만 검증한다.
 * 인증서 저장이 실패해도 이미 적용한 프레임은 다시 재생하지 않는다. 재생 도중 실패하면 복구 상태를 폐기해야 한다.
 */
internal class BackupProofCursor(
    private val local: AeronArchive,
    private val settings: RemoteAeronBackupSettings,
    private val split: SplitTradingNodeSettings?,
    private val lineage: ClusterLineage,
    private val executionManifestSha256: String,
    private val artifactIndexSha256: String,
) {
    private val verifier =
        if (split == null) ArchiveRecoveryProof(local, settings.manifest) else ArchiveRecoveryProof(local, split.role, split.configuration)
    private val projection = split?.let { SplitArchiveProjection(it.role, it.configuration) }
    private var pinnedSnapshots: List<SnapshotProof>? = null
    private lateinit var firstTerm: RecoveryTerm
    private var projectedThrough = 0L
    private var published: RemotePrefixProof? = null

    fun advance(
        context: ClusterBackup.Context,
        observer: BackupRecordingObserver,
        publish: (RemotePrefixProof) -> Unit,
        onReplayFailure: (Exception) -> Unit,
    ): Boolean {
        if (context.stateCounter().get() !=
            ClusterBackup.State.BACKING_UP
                .code()
                .toLong()
        ) {
            return false
        }
        val entries = observer.entries()
        val snapshots = pinnedSnapshots ?: pinSnapshots(entries) ?: return false
        val proof = nextProof(entries, snapshots, durablePosition(context, observer)) ?: return false
        if (projection != null) {
            if (proof.recoverableThrough < projectedThrough) return false
            try {
                verifier.replayApplicationFrames(proof, projectedThrough) { projection.apply(it) }
                require(proof.appliedThrough == 0L || projection.isReady) { "split role history is not ready" }
                projectedThrough = proof.recoverableThrough
            } catch (failure: Exception) {
                onReplayFailure(failure)
                throw failure
            }
        }
        publish(proof)
        published = proof
        return true
    }

    private fun pinSnapshots(entries: List<BackupRecordingEntry>): List<SnapshotProof>? {
        val consensus = entries.lastOrNull { it.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && it.serviceId == -1 } ?: return null
        val service =
            entries.lastOrNull {
                it.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && it.serviceId == 0 &&
                    it.logPosition == consensus.logPosition &&
                    it.leadershipTermId == consensus.leadershipTermId &&
                    it.termBaseLogPosition == consensus.termBaseLogPosition
            } ?: return null
        val log =
            entries.lastOrNull {
                it.type == RecordingLog.ENTRY_TYPE_TERM &&
                    it.leadershipTermId == consensus.leadershipTermId &&
                    it.termBaseLogPosition == consensus.termBaseLogPosition
            } ?: return null
        val snapshots = listOf(verifier.verifySnapshot(consensus), verifier.verifySnapshot(service))
        firstTerm = RecoveryTerm(log.recordingId, log.leadershipTermId, log.termBaseLogPosition, log.timestamp)
        pinnedSnapshots = snapshots
        return snapshots
    }

    private fun durablePosition(
        context: ClusterBackup.Context,
        observer: BackupRecordingObserver,
    ): Long {
        val recordingId = firstTerm.recordingId
        val observed = observer.position(recordingId)
        val livePosition = context.liveLogPositionCounter().get()
        if (split == null) return maxOf(observed, livePosition)
        val reader = local.context().aeron().countersReader()
        val counter = RecordingPos.findCounterIdByRecording(reader, recordingId, local.archiveId())
        if (counter == CountersReader.NULL_COUNTER_ID || !RecordingPos.isActive(reader, counter, recordingId)) return -1L
        return minOf(reader.getCounterValue(counter), livePosition)
    }

    private fun nextProof(
        entries: List<BackupRecordingEntry>,
        snapshots: List<SnapshotProof>,
        durable: Long,
    ): RemotePrefixProof? {
        val previous = published
        val snapshotPosition = snapshots.first().entry.logPosition
        val through = previous?.recoverableThrough ?: if (split == null) snapshotPosition else 0L
        if (durable < maxOf(through, snapshotPosition) || previous?.recoverableThrough == durable) return null
        val terms = previous?.terms ?: listOf(firstTerm)
        val tail =
            verifier.verifyTail(
                recordingId = firstTerm.recordingId,
                start = through,
                upper = durable,
                first = terms.last(),
                metadata = entries,
                initialChainSha256 = previous?.tailChainSha256 ?: RemotePrefixProof.EMPTY_TAIL_SHA256,
                initialAppliedThrough = if (split == null) 0L else previous?.appliedThrough ?: 0L,
            )
        if (tail.through < snapshotPosition || previous?.recoverableThrough == tail.through) return null
        return RemotePrefixProof(
            lineage = lineage,
            authorityEpoch = settings.authorityEpoch,
            executionManifestSha256 = executionManifestSha256,
            artifactIndexSha256 = artifactIndexSha256,
            clusterId = settings.clusterId,
            logRecordingId = firstTerm.recordingId,
            recoverableThrough = tail.through,
            snapshots = snapshots,
            terms = terms.dropLast(1) + tail.terms,
            tailChainSha256 = tail.chainSha256,
            genesisChain = split != null,
            appliedThrough = tail.appliedThrough,
        )
    }
}
