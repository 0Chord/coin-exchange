package com.exchange.core.api.trading.infrastructure.recovery

import com.exchange.core.api.trading.infrastructure.aeron.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.history.BoundedTradingStateCodec
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.archive.Archive
import io.aeron.archive.ArchiveThreadingMode
import io.aeron.archive.client.AeronArchive
import io.aeron.archive.status.RecordingPos
import io.aeron.cluster.ClusterBackup
import io.aeron.cluster.ClusterBackupEventsListener
import io.aeron.cluster.ClusterMember
import io.aeron.cluster.RecordingLog
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.agrona.ErrorHandler
import org.agrona.concurrent.status.CountersReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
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

data class RemoteAeronBackupSettings(
    val runRoot: Path,
    val manifest: TradingClusterManifest,
    val consensusEndpoints: String,
    val advertisedHost: String = "127.0.0.1",
    val basePort: Int = 26_000,
    val clusterId: Int = 97,
    val authorityEpoch: Long = 1,
) {
    init {
        require(runRoot.isAbsolute && runRoot.normalize() == runRoot && !Files.isSymbolicLink(runRoot))
        require(consensusEndpoints.isNotBlank() && advertisedHost.isNotBlank() && advertisedHost != "0.0.0.0")
        require(basePort in 1024..65530 && authorityEpoch > 0 && clusterId >= 0)
    }
}

internal fun splitBackupManifestSha256(settings: SplitTradingNodeSettings): String {
    val configuration = settings.configuration
    val manifest = BoundedTradingStateCodec().encodeManifest(configuration.topology.fundsManifest)
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { output ->
        output.writeUTF("exchange-split-backup-manifest-v1")
        output.writeUTF(settings.role.name)
        output.writeInt(settings.clusterId)
        output.writeUTF(configuration.resultTopologySha256)
        output.writeInt(manifest.size)
        output.write(manifest)
    }
    return RemoteRecoveryFiles.sha256(bytes.toByteArray())
}

internal fun splitBackupSourceSha256(
    executionSha256: String,
    sourceRunId: String,
): String = RemoteRecoveryFiles.sha256((executionSha256 + "\n" + sourceRunId).toByteArray(Charsets.UTF_8))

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
    private val metadata = AtomicReference<List<BackupRecordingEntry>>(emptyList())
    private val progress = AtomicReference<BackupLogProgress?>()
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

    private fun start(): RemoteAeronBackup {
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
            // 이미 게시한 집합은 X를 재사용하는 새 작성자로 열지 않고, 기존 실행자를 차단한 뒤 승격해야 한다.
            require(
                !Files.exists(root.resolve(RemoteRecoveryFiles.CERTIFICATE_FILE)),
            ) { "published backup requires explicit fenced recovery" }
        } else {
            RemoteRecoveryFiles.writeForced(identity, authority)
        }
        val bundle = RetainedExecutionBundle.retain(root, settings.manifest)
        if (split == null) require(bundle.executionManifestSha256 == executionManifestSha256)
        val errors = ErrorHandler { failure -> fatal.compareAndSet(null, failure) }
        val directory = root.resolve("driver").toString()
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
        val listener =
            object : ClusterBackupEventsListener {
                override fun onBackupQuery() = Unit

                override fun onPossibleFailure(ex: Exception) {
                    lastCertificationFailure = ex.javaClass.simpleName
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
                    // 소유 agent 스레드에서 RecordingLog.force(2) 이후에 호출한다.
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
        val context =
            ClusterBackup
                .Context()
                .clusterId(settings.clusterId)
                .aeronDirectoryName(directory)
                .clusterDir(root.resolve("cluster").toFile())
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
                .eventsListener(listener)
                .errorHandler(errors)
        backup = ClusterBackup.launch(context)
        certifier =
            Thread({ certify(directory, bundle) }, "remote-recovery-certifier").apply {
                isDaemon = true
                start()
            }
        return this
    }

    private fun certify(
        directory: String,
        bundle: RetainedBundleProof,
    ) {
        try {
            AeronArchive.connect(localArchive(directory)).use { local ->
                val verifier = if (split == null) ArchiveRecoveryProof(local, settings.manifest) else ArchiveRecoveryProof(local, split)
                val projection = split?.let { SplitArchiveProjection(it.role, it.configuration) }
                var pinnedSnapshots: List<SnapshotProof>? = null
                var recordingId = -1L
                var through = -1L
                var projectedThrough = 0L
                var applicationThrough = 0L
                var chain = RemotePrefixProof.EMPTY_TAIL_SHA256
                var terms = emptyList<RecoveryTerm>()
                while (!stopping.get() && fatal.get() == null) {
                    try {
                        val actual = requireNotNull(backup).context()
                        if (actual.stateCounter().get() !=
                            ClusterBackup.State.BACKING_UP
                                .code()
                                .toLong()
                        ) {
                            Thread.sleep(5)
                            continue
                        }
                        val entries = metadata.get()
                        if (pinnedSnapshots == null) {
                            val consensus = entries.lastOrNull { it.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && it.serviceId == -1 }
                            if (consensus == null) {
                                Thread.sleep(5)
                                continue
                            }
                            val service =
                                entries.lastOrNull {
                                    it.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && it.serviceId == 0 &&
                                        it.logPosition == consensus.logPosition &&
                                        it.leadershipTermId == consensus.leadershipTermId &&
                                        it.termBaseLogPosition == consensus.termBaseLogPosition
                                }
                            if (service == null) {
                                Thread.sleep(5)
                                continue
                            }
                            val log =
                                entries.lastOrNull {
                                    it.type == RecordingLog.ENTRY_TYPE_TERM &&
                                        it.leadershipTermId == consensus.leadershipTermId &&
                                        it.termBaseLogPosition == consensus.termBaseLogPosition
                                }
                            if (log == null) {
                                Thread.sleep(5)
                                continue
                            }
                            pinnedSnapshots = listOf(verifier.verifySnapshot(consensus), verifier.verifySnapshot(service))
                            recordingId = log.recordingId
                            through = if (split == null) consensus.logPosition else 0L
                            terms =
                                listOf(
                                    RecoveryTerm(recordingId, log.leadershipTermId, log.termBaseLogPosition, log.timestamp),
                                )
                        }
                        // 설정에 따른 Archive의 force(true)가 끝난 뒤에만 RecordingPos를 전진시킨다.
                        val observedProgress = progress.get()?.takeIf { it.recordingId == recordingId }?.position ?: -1
                        val livePosition = actual.liveLogPositionCounter().get()
                        val durable =
                            if (split == null) {
                                maxOf(observedProgress, livePosition)
                            } else {
                                // 최초 recording 위치는 progress callback보다 먼저 게시될 수 있다.
                                val reader = local.context().aeron().countersReader()
                                val counter = RecordingPos.findCounterIdByRecording(reader, recordingId, local.archiveId())
                                if (counter == CountersReader.NULL_COUNTER_ID || !RecordingPos.isActive(reader, counter, recordingId)) {
                                    -1L
                                } else {
                                    minOf(reader.getCounterValue(counter), livePosition)
                                }
                            }
                        val snapshotPosition = requireNotNull(pinnedSnapshots).first().entry.logPosition
                        if (durable < maxOf(through, snapshotPosition)) {
                            Thread.sleep(5)
                            continue
                        }
                        if (certificate != null && durable == through) {
                            Thread.sleep(5)
                            continue
                        }
                        val tail =
                            verifier.verifyTail(
                                recordingId = recordingId,
                                start = through,
                                upper = durable,
                                first = terms.last(),
                                metadata = entries,
                                initialChainSha256 = chain,
                                initialAppliedThrough = if (split == null) 0L else applicationThrough,
                            )
                        if (tail.through < snapshotPosition || (certificate != null && tail.through == through)) {
                            Thread.sleep(5)
                            continue
                        }
                        val nextTerms = terms.dropLast(1) + tail.terms
                        val proof =
                            RemotePrefixProof(
                                lineage = lineage,
                                authorityEpoch = settings.authorityEpoch,
                                executionManifestSha256 = executionManifestSha256,
                                artifactIndexSha256 = bundle.artifactIndexSha256,
                                clusterId = settings.clusterId,
                                logRecordingId = recordingId,
                                recoverableThrough = tail.through,
                                snapshots = requireNotNull(pinnedSnapshots),
                                terms = nextTerms,
                                tailChainSha256 = tail.chainSha256,
                                genesisChain = split != null,
                                appliedThrough = tail.appliedThrough,
                            )
                        if (projection != null) {
                            if (proof.recoverableThrough < projectedThrough) {
                                Thread.sleep(5)
                                continue
                            }
                            try {
                                verifier.replayApplicationFrames(proof, projectedThrough) { projection.apply(it) }
                                require(proof.appliedThrough == 0L || projection.isReady) { "split role history is not ready" }
                                projectedThrough = proof.recoverableThrough
                            } catch (failure: Exception) {
                                // 적용이 일부 진행된 상태에 같은 입력을 다시 쓰지 않는다.
                                fatal.compareAndSet(null, failure)
                                throw failure
                            }
                        }
                        certificate =
                            RemoteRecoveryFiles.publish(
                                settings.runRoot,
                                proof.encode(),
                                lineage,
                                settings.authorityEpoch,
                                tail.through,
                                executionManifestSha256,
                            )
                        if (split != null) publishedRoleProof = proof
                        through = tail.through
                        applicationThrough = tail.appliedThrough
                        terms = nextTerms
                        chain = tail.chainSha256
                        lastCertificationFailure = null
                    } catch (
                        interrupted: InterruptedException,
                    ) {
                        if (!stopping.get()) throw interrupted
                    } catch (
                        failure: Exception,
                    ) {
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
            ArchiveRecoveryProof(local, role).replayApplicationFrames(proof, fromPosition, accept)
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

/** 독립된 네 번째 프로세스의 진입점이다. primary를 시작하거나 기존 recording을 삭제하지 않는다. */
object RemoteAeronBackupMain {
    @JvmStatic fun main(args: Array<String>) {
        val options =
            args.toList().chunked(2).associate {
                require(it.size == 2 && it[0].startsWith("--"))
                it[0] to it[1]
            }
        val root = Path.of(requireNotNull(options["--run-root"]))
        val manifest = BoundedTradingStateCodec().decodeManifest(Files.readAllBytes(Path.of(requireNotNull(options["--manifest"]))))
        val settings =
            RemoteAeronBackupSettings(
                root,
                manifest,
                requireNotNull(options["--consensus-endpoints"]),
                options["--host"] ?: "127.0.0.1",
                options["--base-port"]?.toInt() ?: 26_000,
                options["--cluster-id"]?.toInt() ?: 97,
                options["--authority-epoch"]?.toLong() ?: 1,
            )
        RemoteAeronBackup.launch(settings).use { backup ->
            val signal = CountDownLatch(1)
            Runtime.getRuntime().addShutdownHook(Thread { signal.countDown() })
            println("BACKUP_STARTED root=$root authority=${settings.authorityEpoch}")
            var published = -1L
            while (!signal.await(100, TimeUnit.MILLISECONDS)) {
                backup.checkHealthy()
                backup.certificate?.let {
                    if (it.recoverableThrough >
                        published
                    ) {
                        published = it.recoverableThrough
                        println("REMOTE_PROTECTED through=$published proof=${it.recoveryManifestSha256}")
                    }
                }
            }
        }
    }
}
