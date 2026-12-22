package com.exchange.core.api.trading.infrastructure.aeron.bootstrap

import com.exchange.core.api.trading.infrastructure.aeron.cluster.FundsArchiveCapture
import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.delivery.orders.FundsOrderDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_REPLAY_ALIAS_PREFIX
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_REPLAY_STREAM_ID
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_RESPONSE_ALIAS
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_QUERY_RESPONSE_STREAM_ID
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Aeron
import io.aeron.archive.Archive
import io.aeron.archive.ArchiveThreadingMode
import io.aeron.archive.client.ArchiveEvent
import io.aeron.archive.client.ArchiveException
import io.aeron.cluster.ClusterControl
import io.aeron.cluster.ConsensusModule
import io.aeron.cluster.ElectionState
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.cluster.service.ClusteredServiceContainer
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import io.aeron.driver.exceptions.InvalidChannelException
import io.aeron.exceptions.AeronException
import org.agrona.ErrorHandler
import org.agrona.SemanticVersion
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 역할별 고정 설정과 기록을 소유하는 명시적 개발 노드다. */
internal class DevelopmentSplitTradingNode private constructor(
    val settings: SplitTradingNodeSettings,
    private val serviceDecorator: (SplitTradingClusterAdapter) -> ClusteredService,
    private val deliveryFactory: ((SplitTradingClusterAdapter) -> FundsOrderDeliveryAgent)?,
    private val resultDeliveryFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)?,
    private val orderConnectionFactory: SplitOrderDeliveryConnectionFactory,
    private val resultConnectionFactory: SplitResultDeliveryConnectionFactory,
    private val fundsSharedNetworkDriver: Boolean,
    fundsCapture: FundsArchiveCapture?,
    private val startupCanvassTimeoutNs: Long?,
    resultCodec: SplitResultDeliveryCodec,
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
    private var archiveApplied: SplitArchiveProgress? = null
    private val service =
        SplitTradingClusterAdapter(
            settings.role,
            settings.configuration,
            ::fail,
            settings.resultDeliveryEnabled,
            onArchiveApplied = if (settings.configuration.archiveQueryEnabled) ::publishArchiveApplied else null,
            fundsCapture = fundsCapture,
            onDeliveryGeneration = { tasks?.wake() },
            resultCodec = resultCodec,
        )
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
        checkNotNull(archiveApplied).publish(service.runtimeConfiguration, position)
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
        val errors = ErrorHandler { error -> if (isSplitNodeFatalError(error)) fail(error) }
        val contexts = TradingNodeContexts.split(settings, errors)
        contexts.requireAvailablePorts(settings.lastPortOffset)
        driver = MediaDriver.launch(contexts.driver(fundsSharedNetworkDriver))
        if (settings.configuration.archiveQueryEnabled) registerArchiveProgress(errors)
        archive = Archive.launch(contexts.archive(syncLevel = 2, mode = archiveThreadingMode()))
        val version = tradingAppVersion()
        consensus = ConsensusModule.launch(consensusContext(contexts, version))
        container =
            ClusteredServiceContainer.launch(
                contexts
                    .service()
                    .clusteredService(serviceDecorator(service))
                    .apply { if (version != null) appVersion(version) }
                    .terminationHook { fail(IllegalStateException("분리 서비스가 종료됐습니다")) },
            )
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.startupTimeoutMs)
        while (!service.started || checkNotNull(consensus).context().electionStateCounter().get() != ElectionState.CLOSED.code().toLong()) {
            error?.let { throw IllegalStateException("분리 노드 기동 실패", it) }
            check(System.nanoTime() < deadline) { "분리 노드 기동 기한을 초과했습니다" }
            Thread.sleep(1)
        }
        check(storageLevels == listOf(2, 2, 2))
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

    private fun registerArchiveProgress(errors: ErrorHandler) {
        val client = Aeron.connect(Aeron.Context().aeronDirectoryName(settings.transport.driverDirectory).errorHandler(errors))
        archiveProgressClient = client
        archiveApplied = SplitArchiveProgress(client, settings)
    }

    /** 자금 노드에서는 원장 재생과 새 로그 기록의 스레드를 분리한다. */
    private fun archiveThreadingMode(): ArchiveThreadingMode =
        if (settings.role == TradingServiceRole.FUNDS && settings.configuration.archiveQueryEnabled) {
            ArchiveThreadingMode.DEDICATED
        } else {
            ArchiveThreadingMode.SHARED
        }

    private fun tradingAppVersion(): Int? =
        when {
            settings.configuration.compactGtcAdmission64Enabled -> SemanticVersion.compose(10, 0, 0)
            settings.configuration.compactGtcResult32Enabled -> SemanticVersion.compose(9, 0, 0)
            settings.configuration.compactLimitDispatchEnabled -> SemanticVersion.compose(7, 0, 0)
            settings.configuration.compactResultBatchEnabled -> SemanticVersion.compose(6, 0, 0)
            settings.configuration.inputContractVersion == 2 -> SemanticVersion.compose(5, 0, 0)
            else -> null
        }

    private fun consensusContext(
        contexts: TradingNodeContexts,
        version: Int?,
    ): ConsensusModule.Context {
        val fragments =
            if (settings.role == TradingServiceRole.FUNDS) settings.fundsFragmentLimit else TradingAeronRuntime.INGRESS_FRAGMENT_LIMIT
        return contexts
            .consensus(fragments)
            .maxConcurrentSessions(16)
            .apply {
                if (version != null) appVersion(version)
                this@DevelopmentSplitTradingNode.startupCanvassTimeoutNs?.let { startupCanvassTimeoutNs(it) }
                if (settings.role == TradingServiceRole.FUNDS && settings.fundsFragmentLimit == 24 &&
                    System.getProperty(ClusteredServiceContainer.Configuration.LOG_FRAGMENT_LIMIT_PROP_NAME) == null
                ) {
                    logFragmentLimit(settings.fundsFragmentLimit)
                }
            }.terminationHook { fail(IllegalStateException("분리 consensus가 종료됐습니다")) }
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
            fundsCapture: FundsArchiveCapture? = null,
            resultCodec: SplitResultDeliveryCodec =
                SplitResultDeliveryCodec(settings.configuration.genesisConfiguration.inputContractVersion),
            deliveryFactory: ((SplitTradingClusterAdapter) -> FundsOrderDeliveryAgent)? = null,
        ): DevelopmentSplitTradingNode =
            start(
                settings,
                AeronSplitOrderDeliveryConnectionFactory,
                AeronSplitResultDeliveryConnectionFactory,
                serviceDecorator,
                resultDeliveryFactory,
                fundsSharedNetworkDriver = fundsSharedNetworkDriver,
                fundsCapture = fundsCapture,
                resultCodec = resultCodec,
                deliveryFactory = deliveryFactory,
            )

        fun start(
            settings: SplitTradingNodeSettings,
            orderConnectionFactory: SplitOrderDeliveryConnectionFactory,
            resultConnectionFactory: SplitResultDeliveryConnectionFactory,
            serviceDecorator: (SplitTradingClusterAdapter) -> ClusteredService = { it },
            resultDeliveryFactory: ((SplitTradingClusterAdapter) -> MatchingResultDeliveryAgent)? = null,
            fundsSharedNetworkDriver: Boolean = false,
            fundsCapture: FundsArchiveCapture? = null,
            startupCanvassTimeoutNs: Long? = null,
            resultCodec: SplitResultDeliveryCodec =
                SplitResultDeliveryCodec(settings.configuration.genesisConfiguration.inputContractVersion),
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
                fundsCapture = fundsCapture,
                startupCanvassTimeoutNs = startupCanvassTimeoutNs,
                resultCodec = resultCodec,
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
    if (error is ArchiveEvent && isClosedQueryResponse(error)) return false
    if (error is ArchiveException && error.errorCode() == ArchiveException.GENERIC) {
        val message = error.message.orEmpty()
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

/** Aeron은 재생 실패를 이미 종료된 조회 세션에 알릴 때 별도의 ArchiveEvent를 보낸다. */
private fun isClosedQueryResponse(event: ArchiveEvent): Boolean {
    if (event.category() != AeronException.Category.ERROR) return false
    val message = event.message ?: return false
    if (!message.startsWith("ERROR - response publication is closed: ControlSession{") ||
        !message.contains(", state=DONE, controlPublication=Publication{") || !message.contains(", isClosed=true,")
    ) {
        return false
    }
    val channel = message.substringAfter(", streamId=$SPLIT_QUERY_RESPONSE_STREAM_ID, channel='", "").substringBefore("'")
    return channel.startsWith("aeron:ipc?") && "alias=$SPLIT_QUERY_RESPONSE_ALIAS" in channel.substringAfter('?').split('|')
}
