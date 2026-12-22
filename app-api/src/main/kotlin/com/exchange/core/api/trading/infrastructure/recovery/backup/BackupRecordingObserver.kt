package com.exchange.core.api.trading.infrastructure.recovery.backup

import com.exchange.core.api.trading.infrastructure.recovery.proof.BackupLogProgress
import com.exchange.core.api.trading.infrastructure.recovery.proof.BackupRecordingEntry
import io.aeron.cluster.ClusterBackupEventsListener
import io.aeron.cluster.ClusterMember
import io.aeron.cluster.RecordingLog
import java.util.concurrent.atomic.AtomicReference

/** 백업 에이전트가 동기화를 마친 로그 목록과 기록 진행 위치를 검증 스레드에 전달한다. */
internal class BackupRecordingObserver(
    private val onFailure: (String) -> Unit,
) : ClusterBackupEventsListener {
    private val metadata = AtomicReference<List<BackupRecordingEntry>>(emptyList())
    private val progress = AtomicReference<BackupLogProgress?>()

    fun entries(): List<BackupRecordingEntry> = metadata.get()

    fun position(recordingId: Long): Long = progress.get()?.takeIf { it.recordingId == recordingId }?.position ?: -1L

    override fun onBackupQuery() = Unit

    override fun onPossibleFailure(ex: Exception) {
        onFailure(ex.javaClass.simpleName)
    }

    override fun onBackupResponse(
        members: Array<ClusterMember>,
        source: ClusterMember,
        snapshots: List<RecordingLog.Snapshot>,
    ) = Unit

    override fun onUpdatedRecordingLog(
        recordingLog: RecordingLog,
        snapshots: List<RecordingLog.Snapshot>,
    ) {
        metadata.set(
            recordingLog.entries().filter { it.isValid }.map {
                BackupRecordingEntry(
                    it.recordingId,
                    it.leadershipTermId,
                    it.termBaseLogPosition,
                    it.logPosition,
                    it.timestamp,
                    it.serviceId,
                    it.type,
                )
            },
        )
    }

    override fun onLiveLogProgress(
        recordingId: Long,
        recordingPosCounterId: Long,
        logPosition: Long,
    ) {
        progress.set(BackupLogProgress(recordingId, logPosition))
    }
}
