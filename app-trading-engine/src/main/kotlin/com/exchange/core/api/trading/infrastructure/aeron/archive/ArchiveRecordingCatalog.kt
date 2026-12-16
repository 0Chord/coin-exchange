package com.exchange.core.api.trading.infrastructure.aeron.archive

import io.aeron.Aeron
import io.aeron.archive.client.AeronArchive
import io.aeron.cluster.ConsensusModule
import io.aeron.cluster.RecordingLog
import io.aeron.cluster.client.ClusterException
import io.aeron.driver.Configuration
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

internal class ArchiveRecordingCatalog(
    private val replayReuse: ArchiveReplayReuseMetrics?,
) {
    private var openRecordingLog: OpenRecordingLog? = null

    fun keepFor(
        leader: ArchiveLeader,
        archiveAeron: Aeron?,
    ) {
        openRecordingLog?.let { opened ->
            if (opened.memberId != leader.connection.member.memberId || opened.term != leader.term || archiveAeron !== leader.aeron) {
                closeRecordingLog()
            }
        }
    }

    fun readRecordingLog(
        leader: ArchiveLeader,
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
            val reloaded =
                try {
                    existing.log.reload()
                    true
                } catch (_: ClusterException) {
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

    fun closeRecordingLog() {
        val opened = openRecordingLog
        openRecordingLog = null
        opened?.log?.close()
    }

    fun recordingSession(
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
}
