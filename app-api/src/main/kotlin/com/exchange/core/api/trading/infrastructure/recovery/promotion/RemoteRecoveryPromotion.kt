package com.exchange.core.api.trading.infrastructure.recovery.promotion

import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.recovery.bundle.RetainedExecutionBundle
import com.exchange.core.api.trading.infrastructure.recovery.proof.ArchiveRecoveryProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.BackupRecordingEntry
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.run.DevelopmentFundingRun
import com.exchange.core.api.trading.infrastructure.recovery.run.PrimaryProcessFence
import com.exchange.core.api.trading.infrastructure.recovery.run.RemotePromotionAuthority
import io.aeron.archive.Archive
import io.aeron.archive.ArchiveThreadingMode
import io.aeron.archive.client.AeronArchive
import io.aeron.cluster.RecordingLog
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit

/** 명시적으로 수행하는 재해 복구 작업이다. 기존 투표 멤버와 백업 작성자를 모두 차단해야 한다.
 * 네 번째 Archive를 한 번 복사하고 인증된 집합을 다시 검증한 뒤, 인증되지 않은 뒷부분을
 * 잘라 내고 실제 Aeron 복구 계획을 만든다. 금융 명령은 실행하지 않는다.
 */
internal object RemoteRecoveryPromotion {
    const val MAX_COPY_BYTES = 64L * 1024 * 1024 * 1024

    fun prepare(
        backupRoot: Path,
        target: DevelopmentFundingSettings,
        fence: PrimaryProcessFence,
    ): DevelopmentFundingSettings {
        require(backupRoot.isAbsolute && !Files.isSymbolicLink(backupRoot) && !Files.isSymbolicLink(target.runRoot))
        require(!target.recoverExisting && target.archiveFileSyncLevel == 2)
        val manifest = requireNotNull(target.boundedManifest)
        fence.verifyStoppedAndStorageAbsent()
        FileChannel.open(backupRoot.resolve("authority.lock"), CREATE, WRITE).use { channel ->
            checkNotNull(channel.tryLock()) { "backup writer must be stopped before promotion" }.use {
                val (certificate, encodedProof) = RemoteRecoveryFiles.readProof(backupRoot)
                val proof = RemotePrefixProof.decode(encodedProof)
                require(proof.lineage == manifest.lineage && proof.authorityEpoch == certificate.authorityEpoch)
                require(
                    proof.recoverableThrough == certificate.recoverableThrough &&
                        proof.executionManifestSha256 == certificate.executionManifestSha256,
                )
                require(proof.clusterId == target.clusterId)
                require(proof.executionManifestSha256 == RemoteRecoveryFiles.sha256(BoundedTradingStateCodec().encodeManifest(manifest))) {
                    "promotion target full execution manifest differs"
                }
                val authority = RemotePromotionAuthority.claim(backupRoot, certificate, target)
                if (RemotePromotionAuthority.completed(backupRoot, authority, target)) return target.copy(recoverExisting = true)
                require(!Files.exists(target.runRoot)) { "incomplete promotion remains fenced; automatic target overwrite is forbidden" }
                val bundle = RetainedExecutionBundle.verify(backupRoot, manifest)
                require(
                    bundle.executionManifestSha256 == proof.executionManifestSha256 &&
                        bundle.artifactIndexSha256 == proof.artifactIndexSha256,
                )
                DevelopmentFundingRun.open(target).use {
                    RemotePromotionAuthority.beginTarget(target, authority)
                    prepareArchive(
                        backupRoot,
                        target.runRoot,
                        proof,
                        proof.snapshots
                            .first()
                            .entry.logPosition,
                    ) { archive ->
                        ArchiveRecoveryProof(archive, manifest)
                    }
                    RemoteRecoveryFiles.writeForced(target.runRoot.resolve("promoted-recovery-proof.bin"), encodedProof)
                    fence.verifyStoppedAndStorageAbsent()
                    RemotePromotionAuthority.complete(backupRoot, target.runRoot, authority)
                }
                return target.copy(recoverExisting = true)
            }
        }
    }

    internal fun prepareArchive(
        backupRoot: Path,
        targetRoot: Path,
        proof: RemotePrefixProof,
        logHashStart: Long,
        createVerifier: (AeronArchive) -> ArchiveRecoveryProof,
    ) {
        val sourceEntries = readRecordingEntries(backupRoot.resolve("cluster"))
        require(proof.snapshots.all { it.entry in sourceEntries }) { "외부 스냅샷 기록 위치가 다릅니다" }
        for (term in if (proof.genesisChain) emptyList() else proof.terms) {
            require(
                sourceEntries.any { entry ->
                    entry.type == RecordingLog.ENTRY_TYPE_TERM && entry.recordingId == term.recordingId &&
                        entry.leadershipTermId == term.leadershipTermId && entry.termBaseLogPosition == term.basePosition
                },
            ) { "외부 로그의 리더 임기 기록이 다릅니다" }
        }
        copyClosedArchive(backupRoot.resolve("archive"), targetRoot.resolve("archive"))
        verifyArchive(
            targetRoot = targetRoot,
            proof = proof,
            logHashStart = logHashStart,
            sourceEntries = sourceEntries,
            truncateUnprotectedTail = true,
            createVerifier = createVerifier,
        )
        writeRecordingLog(targetRoot.resolve("cluster"), proof)
        FileChannel.open(targetRoot, READ).use { it.force(true) }
    }

    internal fun verifyPreparedSplitArchive(
        targetRoot: Path,
        proof: RemotePrefixProof,
        settings: SplitTradingNodeSettings,
    ) {
        require(proof.genesisChain)
        val terms = readRecordingEntries(targetRoot.resolve("cluster"))
        require(proof.snapshots.all { it.entry in terms })
        verifyArchive(targetRoot, proof, 0L, terms, truncateUnprotectedTail = false) { archive ->
            ArchiveRecoveryProof(archive, settings.role, settings.configuration)
        }
    }

    private fun readRecordingEntries(clusterDirectory: Path): List<BackupRecordingEntry> {
        val file = clusterDirectory.resolve("recording.log")
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) > 0) { "외부 recording.log가 없습니다" }
        return RecordingLog(clusterDirectory.toFile(), false).use { log ->
            log.entries().filter { it.isValid }.map { entry ->
                BackupRecordingEntry(
                    entry.recordingId,
                    entry.leadershipTermId,
                    entry.termBaseLogPosition,
                    entry.logPosition,
                    entry.timestamp,
                    entry.serviceId,
                    entry.type,
                )
            }
        }
    }

    private fun verifyArchive(
        targetRoot: Path,
        proof: RemotePrefixProof,
        logHashStart: Long,
        sourceEntries: List<BackupRecordingEntry>,
        truncateUnprotectedTail: Boolean,
        createVerifier: (AeronArchive) -> ArchiveRecoveryProof,
    ) {
        val driverDirectory = targetRoot.resolve("promotion-driver").toString()
        val driverContext =
            MediaDriver
                .Context()
                .aeronDirectoryName(driverDirectory)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
        val clientContext =
            AeronArchive
                .Context()
                .aeronDirectoryName(driverDirectory)
                .controlRequestChannel("aeron:ipc")
                .controlResponseChannel("aeron:ipc")
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(20))
        MediaDriver.launch(driverContext).use {
            Archive.launch(verificationArchiveContext(targetRoot, driverDirectory)).use {
                AeronArchive.connect(clientContext).use { archive ->
                    val verifier = createVerifier(archive)
                    require(proof.snapshots.map { verifier.verifySnapshot(it.entry) } == proof.snapshots) {
                        "복사한 스냅샷이 외부 증명과 다릅니다"
                    }
                    val tail =
                        verifier.verifyTail(
                            proof.logRecordingId,
                            logHashStart,
                            proof.recoverableThrough,
                            proof.terms.first(),
                            sourceEntries,
                            RemotePrefixProof.EMPTY_TAIL_SHA256,
                        )
                    require(
                        tail.through == proof.recoverableThrough && tail.terms == proof.terms &&
                            tail.chainSha256 == proof.tailChainSha256 &&
                            (!proof.genesisChain || tail.appliedThrough == proof.appliedThrough),
                    ) { "복사한 로그에서 증명된 위치를 재현할 수 없습니다" }
                    val stop = archive.getStopPosition(proof.logRecordingId)
                    require(stop >= proof.recoverableThrough)
                    if (stop > proof.recoverableThrough && truncateUnprotectedTail) {
                        archive.truncateRecording(proof.logRecordingId, proof.recoverableThrough)
                    }
                    require(archive.getStopPosition(proof.logRecordingId) == proof.recoverableThrough)
                }
            }
        }
    }

    /** Aeron은 서비스 다음에 합의 모듈의 스냅샷을 읽는다. */
    private fun writeRecordingLog(
        clusterDirectory: Path,
        proof: RemotePrefixProof,
    ) {
        Files.createDirectories(clusterDirectory)
        RecordingLog(clusterDirectory.toFile(), true).use { log ->
            proof.terms.forEachIndexed { index, term ->
                log.appendTerm(term.recordingId, term.leadershipTermId, term.basePosition, term.timestamp)
                val end = proof.terms.getOrNull(index + 1)?.basePosition ?: proof.recoverableThrough
                log.commitLogPosition(term.leadershipTermId, end)
            }
            for (snapshot in proof.snapshots.sortedByDescending { it.entry.serviceId }) {
                val entry = snapshot.entry
                log.appendSnapshot(
                    entry.recordingId,
                    entry.leadershipTermId,
                    entry.termBaseLogPosition,
                    entry.logPosition,
                    entry.timestamp,
                    entry.serviceId,
                )
            }
            log.force(2)
        }
        FileChannel.open(clusterDirectory, READ).use { it.force(true) }
    }

    /** UDP control을 비활성화하면 Aeron 1.53.3은 내부 Archive client의 응답 endpoint를 추론할 수 없다.
     * 검증기와 내부 client는 모두 로컬 IPC로 통신한다.
     */
    internal fun verificationArchiveContext(
        targetRoot: Path,
        driverDirectory: String,
    ): Archive.Context =
        Archive
            .Context()
            .aeronDirectoryName(driverDirectory)
            .archiveDir(targetRoot.resolve("archive").toFile())
            .markFileDir(targetRoot.resolve("promotion-runtime").toFile())
            .fileSyncLevel(2)
            .catalogFileSyncLevel(2)
            .threadingMode(ArchiveThreadingMode.SHARED)
            .controlChannelEnabled(false)
            .localControlChannel("aeron:ipc")
            .archiveClientContext(AeronArchive.Context().controlRequestChannel("aeron:ipc").controlResponseChannel("aeron:ipc"))
            .replicationChannel("aeron:udp?endpoint=127.0.0.1:0")

    /** catalog와 기록 세그먼트만 복사한다. 이전 프로세스의 heartbeat와 실행 잠금은 복구 근거로 사용할 수 없다. */
    internal fun copyClosedArchive(
        source: Path,
        destination: Path,
    ) {
        require(Files.isDirectory(source, NOFOLLOW_LINKS) && !Files.exists(destination))
        Files.createDirectory(destination)
        var count = 0
        var total = 0L
        val recordingSegment = Regex("[0-9]+-[0-9]+\\.rec")
        Files.list(source).use { paths ->
            paths.forEach { path ->
                require(!Files.isSymbolicLink(path))
                require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "unsupported nested Archive layout" }
                val name = path.fileName.toString()
                if (name != "archive.catalog" && !recordingSegment.matches(name)) return@forEach
                val target = destination.resolve(source.relativize(path))
                count++
                total = Math.addExact(total, Files.size(path))
                require(
                    count <= 100_000 && total <= MAX_COPY_BYTES,
                ) { "development recovery copy exceeds its explicit disk budget" }
                Files.copy(path, target)
                FileChannel.open(target, WRITE).use { it.force(true) }
            }
        }
        require(Files.isRegularFile(destination.resolve("archive.catalog"), NOFOLLOW_LINKS))
        Files.walk(destination).use { paths ->
            paths.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.sorted(Comparator.reverseOrder()).forEach { directory ->
                FileChannel.open(directory, READ).use { it.force(true) }
            }
        }
    }
}
