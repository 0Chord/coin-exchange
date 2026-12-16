package com.exchange.core.api.trading.infrastructure.recovery.backup

import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.recovery.binding.splitBackupManifestSha256
import com.exchange.core.api.trading.infrastructure.recovery.bundle.RetainedBundleProof
import com.exchange.core.api.trading.infrastructure.recovery.bundle.RetainedExecutionBundle
import com.exchange.core.api.trading.infrastructure.recovery.proof.ArchiveRecoveryProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryCertificate
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.run.RemotePromotionAuthority
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.archive.Archive
import io.aeron.archive.ArchiveThreadingMode
import io.aeron.archive.client.AeronArchive
import io.aeron.cluster.ClusterBackup
import io.aeron.cluster.ClusterMember
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.agrona.ErrorHandler
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 투표에 참여하지 않는 백업이 별도의 Driver·Archive·ClusterBackup을 소유한다.
 * 백업 성공 카운터만으로는 충분하지 않다. 인증자는 완전한 Snapshot 집합과 정확한 실행 번들,
 * 커밋·강제 동기화를 마쳤으며 메시지가 온전한 연속 로그 구간도 검증한다.
 */
class RemoteAeronBackup private constructor(
    val settings: RemoteAeronBackupSettings,
    private val split: SplitTradingNodeSettings? = null,
) : AutoCloseable {
    private val lineage =
        if (split?.role == TradingServiceRole.MATCHING) split.configuration.matchingLineage else settings.manifest.lineage
    private val executionManifestSha256 =
        if (split == null) {
            RemoteRecoveryFiles.sha256(BoundedTradingStateCodec().encodeManifest(settings.manifest))
        } else {
            splitBackupManifestSha256(split)
        }
    private val stopping = AtomicBoolean()
    private val fatal = AtomicReference<Throwable?>()
    private val stopped = CountDownLatch(1)
    private lateinit var lockChannel: FileChannel
    private lateinit var lock: FileLock
    private var driver: MediaDriver? = null
    private var archive: Archive? = null
    private var backup: ClusterBackup? = null
    private var certifier: Thread? = null

    @Volatile var certificate: RemoteRecoveryCertificate? = null
        private set

    @Volatile private var publishedRoleProof: RemotePrefixProof? = null

    @Volatile var lastCertificationFailure: String? = null
        private set

    private val observer = BackupRecordingObserver { lastCertificationFailure = it }

    private fun start(): RemoteAeronBackup {
        val root = settings.runRoot
        lockAuthority()
        val bundle = RetainedExecutionBundle.retain(root, settings.manifest)
        if (split == null) require(bundle.executionManifestSha256 == executionManifestSha256)
        val errors = ErrorHandler { failure -> fatal.compareAndSet(null, failure) }
        val directory = root.resolve("driver").toString()
        startArchive(directory, errors)
        backup = ClusterBackup.launch(backupContext(directory, errors))
        certifier =
            Thread({ certify(directory, bundle) }, "remote-recovery-certifier").apply {
                isDaemon = true
                start()
            }
        return this
    }

    private fun lockAuthority() {
        val root = settings.runRoot
        Files.createDirectories(root)
        lockChannel = FileChannel.open(root.resolve("authority.lock"), CREATE, WRITE)
        lock = checkNotNull(lockChannel.tryLock()) { "backup authority already has a writer" }
        require(
            !Files.exists(root.resolve(RemotePromotionAuthority.CLAIM)),
        ) { "backup authority was consumed by a durable promotion claim" }
        val authority = "${lineage.high}:${lineage.low}:${settings.authorityEpoch}".toByteArray()
        val identity = root.resolve("authority-identity.bin")
        if (Files.exists(identity)) {
            require(Files.readAllBytes(identity).contentEquals(authority)) { "backup lineage or authority epoch differs" }
            require(
                !Files.exists(root.resolve(RemoteRecoveryFiles.CERTIFICATE_FILE)),
            ) { "published backup requires explicit fenced recovery" }
        } else {
            RemoteRecoveryFiles.writeForced(identity, authority)
        }
    }

    private fun startArchive(
        directory: String,
        errors: ErrorHandler,
    ) {
        val root = settings.runRoot
        driver =
            MediaDriver.launch(
                MediaDriver
                    .Context()
                    .aeronDirectoryName(directory)
                    .dirDeleteOnStart(true)
                    .dirDeleteOnShutdown(false)
                    .threadingMode(ThreadingMode.SHARED)
                    .errorHandler(errors),
            )
        archive =
            Archive.launch(
                Archive
                    .Context()
                    .aeronDirectoryName(directory)
                    .archiveDir(root.resolve("archive").toFile())
                    .fileSyncLevel(2)
                    .catalogFileSyncLevel(2)
                    .threadingMode(ArchiveThreadingMode.SHARED)
                    .controlChannel("aeron:udp?endpoint=${settings.advertisedHost}:${settings.basePort + 2}")
                    .localControlChannel("aeron:ipc")
                    .replicationChannel("aeron:udp?endpoint=${settings.advertisedHost}:${settings.basePort + 3}")
                    .errorHandler(errors),
            )
    }

    private fun backupContext(
        directory: String,
        errors: ErrorHandler,
    ): ClusterBackup.Context =
        ClusterBackup
            .Context()
            .clusterId(settings.clusterId)
            .aeronDirectoryName(directory)
            .clusterDir(settings.runRoot.resolve("cluster").toFile())
            .archiveContext(localArchive(directory))
            .clusterArchiveContext(
                AeronArchive
                    .Context()
                    .controlRequestChannel("aeron:udp")
                    .controlResponseChannel("aeron:udp?endpoint=${settings.advertisedHost}:${settings.basePort + 4}"),
            ).consensusChannel("aeron:udp?endpoint=${settings.advertisedHost}:${settings.basePort}")
            .catchupEndpoint("${settings.advertisedHost}:${settings.basePort + 1}")
            .clusterConsensusEndpoints(settings.consensusEndpoints)
            .sourceType(ClusterBackup.SourceType.LEADER)
            .initialReplayStart(ClusterBackup.Configuration.ReplayStart.BEGINNING)
            .clusterBackupIntervalNs(TimeUnit.MILLISECONDS.toNanos(100))
            .eventsListener(observer)
            .errorHandler(errors)

    private fun certify(
        directory: String,
        bundle: RetainedBundleProof,
    ) {
        try {
            AeronArchive.connect(localArchive(directory)).use { local ->
                val cursor = BackupProofCursor(local, settings, split, lineage, executionManifestSha256, bundle.artifactIndexSha256)
                while (!stopping.get() && fatal.get() == null) {
                    try {
                        val advanced =
                            cursor.advance(requireNotNull(backup).context(), observer, ::publish) { failure ->
                                fatal.compareAndSet(null, failure)
                            }
                        if (advanced) lastCertificationFailure = null else Thread.sleep(5)
                    } catch (interrupted: InterruptedException) {
                        if (!stopping.get()) throw interrupted
                    } catch (failure: Exception) {
                        lastCertificationFailure =
                            if (split == null) failure.javaClass.simpleName else failure.message ?: failure.javaClass.simpleName
                        Thread.sleep(10)
                    }
                }
            }
        } catch (failure: Throwable) {
            if (!stopping.get()) fatal.compareAndSet(null, failure)
        } finally {
            stopped.countDown()
        }
    }

    private fun publish(proof: RemotePrefixProof) {
        certificate =
            RemoteRecoveryFiles.publish(
                settings.runRoot,
                proof.encode(),
                lineage,
                settings.authorityEpoch,
                proof.recoverableThrough,
                executionManifestSha256,
            )
        if (split != null) publishedRoleProof = proof
    }

    internal fun sourceRunId(): String = requireNotNull(checkNotNull(split).transport.runId)

    /** 파일로 발행을 끝낸 역할 증명을 하나의 값으로 읽는다. */
    internal fun verifiedRoleProof(): RemotePrefixProof? = publishedRoleProof

    internal fun replayApplicationFrames(
        proof: RemotePrefixProof,
        fromPosition: Long,
        accept: (RecordedApplicationFrame) -> Unit,
    ) {
        val role = requireNotNull(split) { "split backup is required" }
        val current = checkNotNull(publishedRoleProof)
        require(
            proof.lineage == lineage && proof.recoverableThrough <= current.recoverableThrough &&
                proof.authorityEpoch == settings.authorityEpoch && proof.executionManifestSha256 == executionManifestSha256,
        )
        require(proof.recoverableThrough < current.recoverableThrough || proof == current)
        val directory = settings.runRoot.resolve("driver").toString()
        AeronArchive.connect(localArchive(directory)).use { local ->
            ArchiveRecoveryProof(local, role.role, role.configuration).replayApplicationFrames(proof, fromPosition, accept)
        }
    }

    fun checkHealthy() {
        fatal.get()?.let { throw IllegalStateException("remote backup stopped; no new public success is protected", it) }
    }

    override fun close() {
        if (!stopping.compareAndSet(false, true)) return
        certifier?.interrupt()
        certifier?.join(25_000)
        backup?.close()
        archive?.close()
        driver?.close()
        if (this::lock.isInitialized && lock.isValid) lock.release()
        if (this::lockChannel.isInitialized) lockChannel.close()
    }

    companion object {
        fun launch(settings: RemoteAeronBackupSettings): RemoteAeronBackup = launch(RemoteAeronBackup(settings))

        internal fun launch(
            settings: RemoteAeronBackupSettings,
            split: SplitTradingNodeSettings,
        ): RemoteAeronBackup {
            require(settings.manifest == split.configuration.topology.fundsManifest && settings.clusterId == split.clusterId)
            require(split.resultDeliveryEnabled && split.configuration.archiveQueryEnabled)
            return launch(RemoteAeronBackup(settings, split))
        }

        internal fun launchSplit(
            runRoot: Path,
            split: SplitTradingNodeSettings,
            advertisedHost: String,
            basePort: Int,
            authorityEpoch: Long,
        ): RemoteAeronBackup {
            val members = ClusterMember.parse(split.transport.members)
            val settings =
                RemoteAeronBackupSettings(
                    runRoot = runRoot,
                    manifest = split.configuration.topology.fundsManifest,
                    consensusEndpoints = members.joinToString(",") { it.consensusEndpoint() },
                    advertisedHost = advertisedHost,
                    basePort = basePort,
                    clusterId = split.clusterId,
                    authorityEpoch = authorityEpoch,
                )
            return launch(settings, split)
        }

        private fun launch(backup: RemoteAeronBackup): RemoteAeronBackup {
            try {
                return backup.start()
            } catch (failure: Throwable) {
                backup.close()
                throw failure
            }
        }

        private fun localArchive(directory: String) =
            AeronArchive
                .Context()
                .aeronDirectoryName(directory)
                .controlRequestChannel("aeron:ipc")
                .controlResponseChannel("aeron:ipc")
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(10))
    }
}
