package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.recovery.PrimaryProcessFence
import com.exchange.core.api.trading.infrastructure.recovery.SplitRemoteRecoveryPromotion
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Aeron
import io.aeron.Counter
import io.aeron.archive.Archive
import io.aeron.archive.ArchiveThreadingMode
import io.aeron.archive.client.ArchiveException
import io.aeron.cluster.ClusterControl
import io.aeron.cluster.ClusterMember
import io.aeron.cluster.ConsensusModule
import io.aeron.cluster.ElectionState
import io.aeron.cluster.MillisecondClusterClock
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.cluster.service.ClusteredServiceContainer
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import io.aeron.driver.exceptions.InvalidChannelException
import io.aeron.exceptions.AeronException
import org.agrona.ErrorHandler
import org.agrona.SemanticVersion
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 일반 main의 역할 차단과 별개로 명시한 개발 실행만 허용한다. */
internal data class SplitTradingNodeSettings(
    val transport: DevelopmentFundingSettings,
    val role: TradingServiceRole,
    val configuration: SplitTradingConfiguration,
    val fundsIngressEndpoints: String,
    val matchingIngressEndpoints: String,
    val mode: String = "DISABLED",
    val matchingTargets: List<SplitMatchingTarget> = emptyList(),
    val fundsFragmentLimit: Int = TradingAeronRuntime.INGRESS_FRAGMENT_LIMIT,
) {
    private val explicitTargets = matchingTargets.isNotEmpty()
    val targets: List<SplitMatchingTarget> =
        Collections.unmodifiableList(
            matchingTargets
                .ifEmpty { listOf(SplitMatchingTarget(configuration.matchingLineage, MATCHING_CLUSTER_ID, matchingIngressEndpoints)) }
                .sortedWith(compareBy({ it.lineage.high }, { it.lineage.low })),
        )
    val resultDeliveryEnabled: Boolean get() = mode == "RESULT_SETTLEMENT_DEV"
    val clusterId: Int get() = if (role == TradingServiceRole.FUNDS) FUNDS_CLUSTER_ID else target(configuration.matchingLineage).clusterId
    val lastPortOffset: Int get() = 6 + 2 * targets.size

    init {
        require(fundsFragmentLimit == TradingAeronRuntime.INGRESS_FRAGMENT_LIMIT || fundsFragmentLimit == 24)
        configuration.requireTransportCompatible(resultDeliveryEnabled)
        require(mode == "ORDER_DELIVERY_DEV" || resultDeliveryEnabled) { "분리 역할은 명시한 개발 모드에서만 실행합니다" }
        if (resultDeliveryEnabled) configuration.requireResultDeliveryCompatible()
        require(role == TradingServiceRole.FUNDS || role == TradingServiceRole.MATCHING)
        require(transport.serviceRole == TradingServiceRole.INTEGRATED) {
            "기존 실행 설정의 역할 차단을 우회하지 않습니다"
        }
        require(transport.boundedManifest == configuration.topology.fundsManifest) { "실행 manifest와 고정 배치가 다릅니다" }
        require(transport.archiveFileSyncLevel == 2)
        require(transport.basePort <= 65535 - lastPortOffset) { "노드와 담당별 두 client의 연속 포트가 필요합니다" }
        require(fundsIngressEndpoints.isNotBlank() && matchingIngressEndpoints.isNotBlank())
        require(targets.size in 1..2 && targets.map { it.lineage }.distinct().size == targets.size)
        require(targets.map { it.lineage }.toSet() == configuration.matchingDeclarations.map { it.lineage }.toSet()) {
            "배치의 모든 매칭 담당에 연결 설정이 하나씩 필요합니다"
        }
        require(targets.all { it.clusterId >= 0 && it.clusterId != FUNDS_CLUSTER_ID })
        require(targets.map { it.clusterId }.distinct().size == targets.size) { "매칭 cluster ID가 중복됐습니다" }
        require(explicitTargets || configuration.matchingDeclarations.size == 1)
        require(matchingIngressEndpoints == target(configuration.matchingLineage).ingressEndpoints) { "선택 담당 ingress가 다릅니다" }
        val funds = ingress(fundsIngressEndpoints)
        val matching = targets.associate { it.lineage to ingress(it.ingressEndpoints) }
        val endpoints = listOf(funds) + matching.values
        val ingressValues = endpoints.flatMap { it.values }
        require(ingressValues.distinct().size == ingressValues.size) { "클러스터별 ingress가 겹칩니다" }
        val own = if (role == TradingServiceRole.FUNDS) funds else matching.getValue(configuration.matchingLineage)
        val declared = ClusterMember.parse(transport.members).associate { it.id() to normalizeEndpoint(it.ingressEndpoint()) }
        require(own == declared) { "자기 역할의 멤버와 ingress 배치가 다릅니다" }
        val self = declared.getValue(transport.memberId)
        require(self.substringAfterLast(':').toInt() == transport.basePort) { "자기 ingress와 실제 노드 기본 포트가 다릅니다" }
        val localHosts = setOf(transport.advertisedHost.lowercase(), self.substringBeforeLast(':'))
        // 자기 ingress만 제외한다. 같은 그룹의 다른 멤버도 응답·서비스 포트와 겹치면 안 된다.
        val peers =
            endpoints.flatMap { group ->
                group.filterKeys { group !== own || it != transport.memberId }.values
            }
        require(
            peers.none { endpoint ->
                val port = endpoint.substringAfterLast(':').toInt()
                endpoint.substringBeforeLast(':') in localHosts &&
                    port <= transport.basePort + lastPortOffset && port + lastPortOffset >= transport.basePort
            },
        ) { "다른 멤버의 서비스·응답 포트가 자기 노드 포트와 겹칩니다" }
        require(transport.runRoot.normalize() == transport.runRoot && !Files.isSymbolicLink(transport.runRoot))
        require(TradingAeronRuntime.TERM_LENGTH_BYTES / 8 >= 32768 + 32) { "분리 메시지가 transport 한도를 넘습니다" }
    }

    fun hasFundsIngress(value: String): Boolean = ingress(value) == ingress(fundsIngressEndpoints)

    fun endpoint(
        matching: Boolean,
        lineage: ClusterLineage = configuration.matchingLineage,
    ): SplitOrderDeliveryEndpoint {
        val target = target(lineage)
        val index = targets.indexOf(target)
        return SplitOrderDeliveryEndpoint(
            transport.driverDirectory,
            if (matching) target.ingressEndpoints else fundsIngressEndpoints,
            transport.endpoint(7 + index * 2 + if (matching) 1 else 0),
            if (matching) target.clusterId else FUNDS_CLUSTER_ID,
            configuration.inputContractVersion,
        )
    }

    private fun target(lineage: ClusterLineage): SplitMatchingTarget =
        requireNotNull(targets.singleOrNull { it.lineage == lineage }) { "등록되지 않은 매칭 담당입니다" }

    fun identityBytes(archivedConfiguration: SplitTradingConfiguration = configuration): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeUTF(
                    if (explicitTargets) {
                        "exchange-split-multiple-matching-run-v1"
                    } else if (resultDeliveryEnabled) {
                        "exchange-split-result-delivery-run-v1"
                    } else {
                        "exchange-split-order-delivery-run-v1"
                    },
                )
                out.writeUTF(mode)
                out.writeUTF(role.name)
                out.writeUTF(
                    if (resultDeliveryEnabled) archivedConfiguration.resultTopologySha256 else archivedConfiguration.topologySha256,
                )
                out.writeUTF(BoundedExecutionIdentity.artifactSha256)
                out.writeUTF(BoundedExecutionIdentity.schemaSha256)
                out.writeInt(clusterId)
                out.writeInt(transport.memberId)
                out.writeUTF(transport.members)
                out.writeUTF(transport.advertisedHost)
                out.writeUTF(transport.bindHost)
                out.writeInt(transport.basePort)
                out.writeUTF(fundsIngressEndpoints)
                out.writeUTF(matchingIngressEndpoints)
                out.writeInt(transport.archiveFileSyncLevel)
                if (explicitTargets) {
                    out.writeLong(configuration.matchingLineage.high)
                    out.writeLong(configuration.matchingLineage.low)
                    out.writeInt(targets.size)
                    for (target in targets) {
                        out.writeLong(target.lineage.high)
                        out.writeLong(target.lineage.low)
                        out.writeInt(target.clusterId)
                        out.writeUTF(target.ingressEndpoints)
                    }
                }
            }
            bytes.toByteArray()
        }

    companion object {
        const val FUNDS_CLUSTER_ID = 198
        const val MATCHING_CLUSTER_ID = 199

        private fun normalizeEndpoint(value: String): String {
            val host = value.substringBeforeLast(':').lowercase()
            val port = value.substringAfterLast(':').toInt()
            require(host.isNotBlank() && host != "0.0.0.0" && port in 1024..65535)
            return "$host:$port"
        }

        private fun ingress(value: String): Map<Int, String> {
            val pairs =
                value.split(',').map { part ->
                    val id = part.substringBefore('=').toInt()
                    require(id >= 0 && part.count { it == '=' } == 1)
                    id to normalizeEndpoint(part.substringAfter('='))
                }
            require(pairs.size in setOf(1, 3) && pairs.map { it.first }.distinct().size == pairs.size)
            require(pairs.map { it.second }.distinct().size == pairs.size)
            return pairs.toMap()
        }
    }
}

/** 실제 노드와 경량 검사에서 같은 담당별 조립을 사용한다. 자금 상태를 추가로 만들지 않는다. */
internal fun splitTradingDeliveryTasks(
    settings: SplitTradingNodeSettings,
    service: SplitTradingClusterAdapter,
    orderConnectionFactory: SplitOrderDeliveryConnectionFactory = AeronSplitOrderDeliveryConnectionFactory,
    resultConnectionFactory: SplitResultDeliveryConnectionFactory = AeronSplitResultDeliveryConnectionFactory,
    onFailure: (Throwable) -> Unit = {},
    nanoTime: () -> Long = System::nanoTime,
    legacyOrderFactory: ((SplitTradingClusterAdapter) -> FundsOrderDeliveryAgent)? = null,
    legacyResultFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)? = null,
): SplitTradingDeliveryTasks {
    require(service.role == settings.role) { "작업 source와 실행 역할이 다릅니다" }
    require(settings.targets.size == 1 || (legacyOrderFactory == null && legacyResultFactory == null)) {
        "단일 담당 factory로 복수 담당 작업을 대체할 수 없습니다"
    }
    val orders =
        if (settings.role == TradingServiceRole.FUNDS) {
            settings.targets.map { target ->
                legacyOrderFactory?.invoke(service) ?: FundsOrderDeliveryAgent(
                    settings.configuration.forMatching(target.lineage),
                    service,
                    settings.endpoint(false, target.lineage),
                    settings.endpoint(true, target.lineage),
                    connectionFactory = orderConnectionFactory,
                    onFailure = onFailure,
                    nanoTime = nanoTime,
                )
            }
        } else {
            emptyList()
        }
    val result =
        if (settings.resultDeliveryEnabled && settings.role == TradingServiceRole.MATCHING) {
            legacyResultFactory?.invoke(service) ?: MatchingResultDeliveryAgent(
                settings.configuration,
                service,
                settings.endpoint(false),
                settings.endpoint(true),
                connectionFactory = resultConnectionFactory,
                onFailure = onFailure,
                nanoTime = nanoTime,
            )
        } else {
            null
        }
    return SplitTradingDeliveryTasks(orders, result)
}

/** 각 작업의 연결/재시도는 독립이고 모든 작업의 생명주기는 노드 하나가 소유한다. */
internal class SplitTradingDeliveryTasks(
    orders: List<FundsOrderDeliveryAgent>,
    val result: MatchingResultDeliveryAgent?,
) : AutoCloseable {
    val orders: List<FundsOrderDeliveryAgent> = Collections.unmodifiableList(orders.toList())
    val failure: Throwable? get() = orders.firstNotNullOfOrNull { it.failure } ?: result?.failure

    fun start() {
        try {
            orders.forEach { it.start() }
            result?.start()
        } catch (error: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    fun wake() {
        orders.forEach { it.wake() }
        result?.wake()
    }

    internal fun doWork(): Int = orders.sumOf { it.doWork() } + (result?.doWork() ?: 0)

    override fun close() {
        var first: Throwable? = null
        for (resource in listOfNotNull(result) + orders) {
            try {
                resource.close()
            } catch (error: Throwable) {
                if (first == null) first = error else first.addSuppressed(error)
            }
        }
        first?.let { throw it }
    }
}

/** 역할별 고정 설정과 기록을 소유하는 명시적 개발 노드다. */
internal class DevelopmentSplitTradingNode private constructor(
    val settings: SplitTradingNodeSettings,
    private val serviceDecorator: (SplitTradingClusterAdapter) -> ClusteredService,
    private val deliveryFactory: ((SplitTradingClusterAdapter) -> FundsOrderDeliveryAgent)?,
    private val resultDeliveryFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)?,
    private val orderConnectionFactory: SplitOrderDeliveryConnectionFactory,
    private val resultConnectionFactory: SplitResultDeliveryConnectionFactory,
    private val fundsSharedNetworkDriver: Boolean,
    fundsArchiveFacts: FundsArchiveFacts?,
    fixtureKeepDirectFundsDispatch: Boolean,
    private val fixtureStartupCanvassTimeoutNs: Long?,
    fixtureCompactGtcResultProof: Boolean,
) : AutoCloseable {
    private val stopped = AtomicBoolean()
    private val failure = AtomicReference<Throwable?>()
    private val signal = CountDownLatch(1)
    private var driver: MediaDriver? = null
    private var archive: Archive? = null
    private var consensus: ConsensusModule? = null
    private var container: ClusteredServiceContainer? = null
    private var run: SplitTradingRun? = null

    @Volatile private var tasks: SplitTradingDeliveryTasks? = null
    private var archiveProgressClient: Aeron? = null
    private var archiveApplied: Counter? = null
    private val service =
        SplitTradingClusterAdapter(
            settings.role,
            settings.configuration,
            ::fail,
            settings.resultDeliveryEnabled,
            onArchiveApplied = if (settings.configuration.archiveQueryEnabled) ::publishArchiveApplied else null,
            fundsArchiveFacts = fundsArchiveFacts,
            onDeliveryGeneration = { tasks?.wake() },
            fixtureKeepDirectFundsDispatch = fixtureKeepDirectFundsDispatch,
            fixtureCompactGtcResultProof = fixtureCompactGtcResultProof,
        )
    val fixtureCompactGtcResultProofEnabled: Boolean get() = service.fixtureCompactGtcResultProofEnabled
    val error: Throwable? get() = failure.get() ?: tasks?.failure
    val isClosed: Boolean get() = stopped.get()
    val role: Cluster.Role get() = Cluster.Role.get(checkNotNull(consensus).context().clusterNodeRoleCounter().get())
    val tradingReady: Boolean get() = service.targetConfigurationReady
    val storageLevels: List<Int>
        get() =
            listOf(
                checkNotNull(archive).context().fileSyncLevel(),
                checkNotNull(archive).context().catalogFileSyncLevel(),
                checkNotNull(consensus).context().fileSyncLevel(),
            )

    internal val consensusContext: ConsensusModule.Context get() = checkNotNull(consensus).context()
    internal val archiveId: Long get() = checkNotNull(archive).context().archiveId()
    internal val driverThreadingMode: ThreadingMode get() = checkNotNull(driver).context().threadingMode()

    fun requestSnapshot(): Boolean {
        check(service.targetConfigurationReady) { "초기화되지 않은 역할의 snapshot은 요청하지 않습니다" }
        return ClusterControl.ToggleState.SNAPSHOT.toggle(checkNotNull(consensus).context().controlToggleCounter())
    }

    private fun publishArchiveApplied(position: Long) {
        checkNotNull(archiveApplied).setRelease(position)
    }

    private fun fail(error: Throwable) {
        if (!stopped.get()) {
            failure.compareAndSet(null, error)
            signal.countDown()
        }
    }

    private fun launch() {
        require(!fundsSharedNetworkDriver || settings.role == TradingServiceRole.FUNDS)
        val config = settings.transport
        run = SplitTradingRun.open(settings)
        val ports = mutableListOf<DatagramSocket>()
        try {
            (0..settings.lastPortOffset).forEach { offset ->
                DatagramSocket(null).also { socket ->
                    ports.add(socket)
                    socket.reuseAddress = false
                    socket.bind(InetSocketAddress(config.bindHost, config.basePort + offset))
                }
            }
        } finally {
            ports.forEach { it.close() }
        }
        val errors = ErrorHandler { error -> if (isSplitNodeFatalError(error)) fail(error) }
        driver =
            MediaDriver.launch(
                MediaDriver
                    .Context()
                    .aeronDirectoryName(config.driverDirectory)
                    .dirDeleteOnStart(false)
                    .dirDeleteOnShutdown(config.driverRoot != null)
                    .spiesSimulateConnection(true)
                    .socketRcvbufLength(TradingAeronRuntime.SOCKET_BUFFER_BYTES)
                    .socketSndbufLength(TradingAeronRuntime.SOCKET_BUFFER_BYTES)
                    .initialWindowLength(TradingAeronRuntime.RECEIVER_WINDOW_BYTES)
                    .apply {
                        if (fundsSharedNetworkDriver) {
                            threadingMode(ThreadingMode.SHARED_NETWORK)
                            sharedNetworkIdleStrategy(TradingAeronRuntime.idleStrategy())
                            conductorIdleStrategy(TradingAeronRuntime.idleStrategy())
                        } else {
                            threadingMode(ThreadingMode.SHARED)
                            sharedIdleStrategy(TradingAeronRuntime.idleStrategy())
                        }
                    }.errorHandler(errors),
            )
        if (settings.configuration.archiveQueryEnabled) {
            // 서비스가 직접 구동하는 client에서 동기 counter 등록을 기다리지 않는다.
            val client = Aeron.connect(Aeron.Context().aeronDirectoryName(config.driverDirectory).errorHandler(errors))
            archiveProgressClient = client
            archiveApplied =
                client.addCounter(
                    SPLIT_ARCHIVE_APPLIED_TYPE_ID,
                    splitArchiveAppliedLabel(settings.clusterId, config.memberId, settings.configuration.resultTopologySha256),
                )
        }
        // 원장 재생이 새 복제 로그의 기록과 같은 스레드를 점유하지 않도록 한다.
        val archiveThreadingMode =
            if (settings.role == TradingServiceRole.FUNDS && settings.configuration.archiveQueryEnabled) {
                ArchiveThreadingMode.DEDICATED
            } else {
                ArchiveThreadingMode.SHARED
            }
        archive =
            Archive.launch(
                Archive
                    .Context()
                    .aeronDirectoryName(config.driverDirectory)
                    .archiveId(settings.clusterId.toLong())
                    .archiveDir(config.archiveDirectory.toFile())
                    .deleteArchiveOnStart(false)
                    .controlChannel(config.udp(4))
                    .localControlChannel("aeron:ipc")
                    .replicationChannel(config.udp(5))
                    .recordingEventsEnabled(false)
                    .segmentFileLength(TradingAeronRuntime.TERM_LENGTH_BYTES)
                    .fileSyncLevel(2)
                    .catalogFileSyncLevel(2)
                    .threadingMode(archiveThreadingMode)
                    .idleStrategySupplier(TradingAeronRuntime::idleStrategy)
                    .errorHandler(errors),
            )
        // 같은 로그를 재생하는 노드가 FOK 접수 묶음과 결과 형식을 동일하게 해석해야 한다.
        val tradingAppVersion =
            when {
                settings.configuration.compactGtcAdmission64Enabled -> SemanticVersion.compose(10, 0, 0)
                settings.configuration.compactGtcResult32Enabled -> SemanticVersion.compose(9, 0, 0)
                settings.configuration.compactLimitDispatchEnabled -> SemanticVersion.compose(7, 0, 0)
                settings.configuration.compactResultBatchEnabled -> SemanticVersion.compose(6, 0, 0)
                settings.configuration.inputContractVersion == 2 -> SemanticVersion.compose(5, 0, 0)
                else -> null
            }
        consensus =
            ConsensusModule.launch(
                ConsensusModule
                    .Context()
                    .aeronDirectoryName(config.driverDirectory)
                    .clusterId(settings.clusterId)
                    .clusterClock(MillisecondClusterClock())
                    .clusterMemberId(config.memberId)
                    .appointedLeaderId(if (config.clustered) -1 else config.memberId)
                    .clusterMembers(config.members)
                    .clusterDir(config.clusterDirectory.toFile())
                    .deleteDirOnStart(false)
                    .ingressChannel(TradingAeronRuntime.UDP_CHANNEL)
                    .ingressFragmentLimit(
                        if (settings.role ==
                            TradingServiceRole.FUNDS
                        ) {
                            settings.fundsFragmentLimit
                        } else {
                            TradingAeronRuntime.INGRESS_FRAGMENT_LIMIT
                        },
                    ).logChannel("${TradingAeronRuntime.LOG_CHANNEL}|control-mode=manual|control=${config.endpoint(2)}")
                    .replicationChannel(config.udp(6))
                    .archiveContext(config.archiveClient())
                    .snapshotChannel("aeron:ipc?term-length=64k|alias=split-snapshot")
                    .maxConcurrentSessions(16)
                    .sessionTimeoutNs(TimeUnit.MILLISECONDS.toNanos(config.sessionTimeoutMs))
                    .fileSyncLevel(2)
                    .apply {
                        if (tradingAppVersion != null) appVersion(tradingAppVersion)
                        fixtureStartupCanvassTimeoutNs?.let { startupCanvassTimeoutNs(it) }
                        if (settings.role == TradingServiceRole.FUNDS && settings.fundsFragmentLimit == 24 &&
                            System.getProperty(ClusteredServiceContainer.Configuration.LOG_FRAGMENT_LIMIT_PROP_NAME) == null
                        ) {
                            logFragmentLimit(settings.fundsFragmentLimit)
                        }
                    }.idleStrategySupplier(TradingAeronRuntime::idleStrategy)
                    .errorHandler(errors)
                    .terminationHook { fail(IllegalStateException("분리 consensus가 종료됐습니다")) },
            )
        container =
            ClusteredServiceContainer.launch(
                ClusteredServiceContainer
                    .Context()
                    .aeronDirectoryName(config.driverDirectory)
                    .clusterId(settings.clusterId)
                    .serviceId(config.serviceId)
                    .clusterDir(config.clusterDirectory.toFile())
                    .archiveContext(config.archiveClient())
                    .snapshotChannel("aeron:ipc?term-length=64k|alias=split-snapshot")
                    .clusteredService(serviceDecorator(service))
                    .apply {
                        if (tradingAppVersion != null) appVersion(tradingAppVersion)
                    }.idleStrategySupplier(TradingAeronRuntime::idleStrategy)
                    .errorHandler(errors)
                    .terminationHook { fail(IllegalStateException("분리 서비스가 종료됐습니다")) },
            )
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.startupTimeoutMs)
        while (!service.started || checkNotNull(consensus).context().electionStateCounter().get() != ElectionState.CLOSED.code().toLong()) {
            error?.let { throw IllegalStateException("분리 노드 기동 실패", it) }
            check(System.nanoTime() < deadline) { "분리 노드 기동 기한을 초과했습니다" }
            Thread.sleep(1)
        }
        check(storageLevels == listOf(2, 2, 2))
        // 먼저 소유권을 저장해야 두 번째 작업의 시작 실패도 첫 작업 정리로 이어진다.
        tasks =
            splitTradingDeliveryTasks(
                settings,
                service,
                orderConnectionFactory = orderConnectionFactory,
                resultConnectionFactory = resultConnectionFactory,
                onFailure = ::fail,
                legacyOrderFactory = deliveryFactory,
                legacyResultFactory = resultDeliveryFactory,
            )
        checkNotNull(tasks).start()
        Thread({
            signal.await()
            close()
        }, "split-trading-owner").apply { isDaemon = true }.start()
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        signal.countDown()
        listOf(tasks, container, archiveApplied, archiveProgressClient, consensus, archive, driver, run).forEach { resource ->
            try {
                resource?.close()
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
            }
        }
    }

    companion object {
        fun start(
            settings: SplitTradingNodeSettings,
            serviceDecorator: (SplitTradingClusterAdapter) -> ClusteredService = { it },
            resultDeliveryFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)? = null,
            fundsSharedNetworkDriver: Boolean = false,
            fundsArchiveFacts: FundsArchiveFacts? = null,
            fixtureKeepDirectFundsDispatch: Boolean = false,
            fixtureCompactGtcResultProof: Boolean = false,
            deliveryFactory: ((SplitTradingClusterAdapter) -> FundsOrderDeliveryAgent)? = null,
        ): DevelopmentSplitTradingNode =
            start(
                settings,
                AeronSplitOrderDeliveryConnectionFactory,
                AeronSplitResultDeliveryConnectionFactory,
                serviceDecorator,
                resultDeliveryFactory,
                fundsSharedNetworkDriver = fundsSharedNetworkDriver,
                fundsArchiveFacts = fundsArchiveFacts,
                fixtureKeepDirectFundsDispatch = fixtureKeepDirectFundsDispatch,
                fixtureCompactGtcResultProof = fixtureCompactGtcResultProof,
                deliveryFactory = deliveryFactory,
            )

        fun start(
            settings: SplitTradingNodeSettings,
            orderConnectionFactory: SplitOrderDeliveryConnectionFactory,
            resultConnectionFactory: SplitResultDeliveryConnectionFactory,
            serviceDecorator: (SplitTradingClusterAdapter) -> ClusteredService = { it },
            resultDeliveryFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)? = null,
            fundsSharedNetworkDriver: Boolean = false,
            fundsArchiveFacts: FundsArchiveFacts? = null,
            fixtureKeepDirectFundsDispatch: Boolean = false,
            fixtureStartupCanvassTimeoutNs: Long? = null,
            fixtureCompactGtcResultProof: Boolean = false,
            deliveryFactory: ((SplitTradingClusterAdapter) -> FundsOrderDeliveryAgent)? = null,
        ): DevelopmentSplitTradingNode =
            DevelopmentSplitTradingNode(
                settings,
                serviceDecorator,
                deliveryFactory,
                resultDeliveryFactory,
                orderConnectionFactory,
                resultConnectionFactory,
                fundsSharedNetworkDriver = fundsSharedNetworkDriver,
                fundsArchiveFacts = fundsArchiveFacts,
                fixtureKeepDirectFundsDispatch = fixtureKeepDirectFundsDispatch,
                fixtureStartupCanvassTimeoutNs = fixtureStartupCanvassTimeoutNs,
                fixtureCompactGtcResultProof = fixtureCompactGtcResultProof,
            ).also { node ->
                try {
                    node.launch()
                } catch (failure: Throwable) {
                    node.close()
                    throw failure
                }
            }
    }
}

/** 일시적 peer DNS 단절은 client가 재연결한다. 업무 오류는 이 분류를 거치지 않고 노드를 차단한다. */
internal fun isSplitNodeFatalError(error: Throwable): Boolean {
    if (error is AeronException && error.category() == AeronException.Category.WARN) return false
    if (error is ArchiveException && error.errorCode() == ArchiveException.GENERIC) {
        val message = error.message.orEmpty()
        // 조회 구독이 취소된 재생 요청은 거래 노드의 장애가 아니다.
        if (message.startsWith("ERROR - no connection established for replayChannel=aeron:ipc?") &&
            message.contains("|alias=$SPLIT_QUERY_REPLAY_ALIAS_PREFIX") &&
            message.contains(", replayStreamId=$SPLIT_QUERY_REPLAY_STREAM_ID, recordingId=")
        ) {
            return false
        }
    }
    if (error is InvalidChannelException &&
        generateSequence(error as Throwable?) { it.cause }.any { it is UnknownHostException }
    ) {
        return false
    }
    return true
}

/** 같은 실행물·고정 설정·기록만 재사용하며 통합 역할의 식별 형식은 유지한다. */
private class SplitTradingRun(
    private val channel: FileChannel,
    private val lock: FileLock,
) : AutoCloseable {
    override fun close() {
        try {
            lock.release()
        } finally {
            channel.close()
        }
    }

    companion object {
        fun open(settings: SplitTradingNodeSettings): SplitTradingRun {
            val config = settings.transport
            val root = config.runRoot
            val expected = settings.identityBytes(settings.configuration.genesisConfiguration)
            if (config.recoverExisting) {
                require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "복구할 분리 실행 루트가 없습니다" }
                SplitRemoteRecoveryPromotion.requireStartupAllowed(settings)
                val identity = root.resolve("split-recovery-identity.bin")
                require(Files.isRegularFile(identity, NOFOLLOW_LINKS) && Files.size(identity) in 1..1_048_576)
                require(Files.readAllBytes(identity).contentEquals(expected)) {
                    "분리 실행물·배치·연결 설정이 원래 기록과 다릅니다"
                }
                for (file in listOf(config.archiveDirectory.resolve("archive.catalog"), config.clusterDirectory.resolve("recording.log"))) {
                    require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) > 0) { "분리 복구 기록이 없습니다" }
                }
            } else {
                require(settings.configuration.previousConfiguration == null) { "새로운 실행에 기존 마켓 활성화 이력을 사용할 수 없습니다" }
                Files.createDirectory(root)
            }
            val channel = FileChannel.open(root.resolve("recovery.lock"), CREATE, WRITE, NOFOLLOW_LINKS)
            try {
                val lock = checkNotNull(channel.tryLock()) { "동일 분리 기록은 한 노드만 소유합니다" }
                PrimaryProcessFence.recordRunningOwner(settings)
                if (!config.recoverExisting) {
                    FileChannel.open(root.resolve("split-recovery-identity.bin"), CREATE_NEW, WRITE).use { output ->
                        val buffer = java.nio.ByteBuffer.wrap(expected)
                        while (buffer.hasRemaining()) output.write(buffer)
                        output.force(true)
                    }
                }
                return SplitTradingRun(channel, lock)
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
        }
    }
}
