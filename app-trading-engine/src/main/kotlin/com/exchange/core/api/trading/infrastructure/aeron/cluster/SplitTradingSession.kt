package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.cluster.service.Cluster
import org.agrona.concurrent.AgentTerminationException

/** 한 서비스가 소유한 자금 또는 매칭 상태. 스냅샷 복원과 마켓 전환 시 조회 기준도 함께 교체한다. */
internal class SplitTradingSession(
    val role: TradingServiceRole,
    val targetConfiguration: SplitTradingConfiguration,
    val resultDeliveryEnabled: Boolean,
    fundsCapture: FundsArchiveCapture?,
    val onMatchingArchiveResult: ((MatchingResultEnvelope) -> Unit)?,
) {
    val fundsArchiveFacts: FundsArchiveFacts? = fundsCapture?.facts
    val expansions = MarketExpansionHistory()
    val configurationHistory = generateSequence(targetConfiguration) { it.previousConfiguration }.toList()

    @Volatile var configuration = targetConfiguration.genesisConfiguration
        private set

    @Volatile var preparedConfiguration: SplitTradingConfiguration? = null
    val recoveryLedgerEnabled = resultDeliveryEnabled && targetConfiguration.recoveryLedgerConfigured
    val directDispatchReads =
        role == TradingServiceRole.FUNDS && resultDeliveryEnabled && configuration.directResultReads &&
            fundsCapture?.liveDispatch != false
    var funds: BoundedFundingState? =
        if (role == TradingServiceRole.FUNDS) configuration.funds(recoveryLedgerEnabled, fundsArchiveFacts, directDispatchReads) else null
        private set
    val directResultReads =
        role == TradingServiceRole.MATCHING && resultDeliveryEnabled && configuration.directResultReads && onMatchingArchiveResult == null
    var matching: ReservedMatchingState? =
        if (role == TradingServiceRole.MATCHING) ReservedMatchingState(configuration.matchingConfiguration, directResultReads) else null
        private set

    var queryContexts = queryContexts(configuration)
        private set
    var queryStreams = queryStreams(configuration)
        private set
    var settlementCalculator =
        configuration.settlementCalculator(reuseSettlementPostings = fundsArchiveFacts?.reusesSettlementPostings == true)
        private set
    lateinit var cluster: Cluster
    val connected: Boolean get() = this::cluster.isInitialized
    lateinit var serviceThread: Thread
    var liveLeader = false
    var snapshotInProgress = false

    @Volatile
    var started: Boolean = false

    @Volatile
    var tradingReady: Boolean = false

    val activeConfigurationVersion: Long? get() =
        configuration.topology.fundsManifest.configurationVersion
            .takeIf { tradingReady }
    val targetConfigurationReady: Boolean get() =
        tradingReady &&
            configuration.topology.fundsManifest.configurationVersion >= targetConfiguration.topology.fundsManifest.configurationVersion

    @Volatile
    var failure: Throwable? = null

    @Volatile
    var lifecycle: TradingLifecycle = TradingLifecycle.UNINITIALIZED
        private set

    @Volatile
    var appliedLogPosition: Long = 0

    @Volatile
    var malformedMessages: Long = 0

    init {
        require(role == TradingServiceRole.FUNDS || role == TradingServiceRole.MATCHING) { "split service requires a split role" }
        require(fundsArchiveFacts == null || (role == TradingServiceRole.FUNDS && configuration.archiveQueryEnabled))
        require(fundsCapture?.liveDispatch != true || directDispatchReads)
        require(onMatchingArchiveResult == null || (role == TradingServiceRole.MATCHING && configuration.archiveQueryEnabled))
    }

    private fun queryContexts(configuration: SplitTradingConfiguration) =
        when (role) {
            TradingServiceRole.FUNDS -> configuration.topology.fundsManifest.markets
            TradingServiceRole.MATCHING -> configuration.matchingConfiguration.markets
            TradingServiceRole.INTEGRATED -> error("split role required")
        }.associateBy { it.market.marketId.value }

    private fun queryStreams(configuration: SplitTradingConfiguration) =
        queryContexts.mapValues { (_, context) ->
            val stream = configuration.dispatchConfiguration.stream(context.market.marketId)
            MatchingResultStream(
                stream.matchingLineage,
                stream.fundsLineage,
                stream.marketId,
                stream.ownershipEpoch,
                stream.configurationVersion,
            )
        }

    fun newFunds(configuration: SplitTradingConfiguration): BoundedFundingState? =
        if (role == TradingServiceRole.FUNDS) configuration.funds(recoveryLedgerEnabled, fundsArchiveFacts, directDispatchReads) else null

    fun newMatching(configuration: SplitTradingConfiguration): ReservedMatchingState? =
        if (role == TradingServiceRole.MATCHING) ReservedMatchingState(configuration.matchingConfiguration, directResultReads) else null

    fun useConfiguration(
        next: SplitTradingConfiguration,
        nextFunds: BoundedFundingState?,
        nextMatching: ReservedMatchingState?,
    ) {
        val targetVersion = targetConfiguration.topology.fundsManifest.configurationVersion
        val sameHistory =
            if (next.topology.fundsManifest.configurationVersion >= targetVersion) {
                generateSequence(next) { it.previousConfiguration }.any {
                    it.resultTopologySha256 == targetConfiguration.resultTopologySha256
                }
            } else {
                configurationHistory.any { it.resultTopologySha256 == next.resultTopologySha256 }
            }
        require(sameHistory) { "market expansion differs from the configured history" }
        funds = nextFunds
        matching = nextMatching
        queryContexts = queryContexts(next)
        queryStreams = queryStreams(next)
        settlementCalculator = next.settlementCalculator(reuseSettlementPostings = fundsArchiveFacts?.reusesSettlementPostings == true)
        configuration = next
    }

    fun refreshReadiness() {
        lifecycle = funds?.lifecycle ?: checkNotNull(matching).lifecycle
        tradingReady = started && failure == null && lifecycle == TradingLifecycle.RUNNING
    }

    fun ensureRunning() {
        failure?.let { throw AgentTerminationException("분리 역할 서비스가 중단됐습니다", it) }
        check(started && Thread.currentThread() === serviceThread) { "분리 상태는 실행 중인 서비스 스레드에서만 접근합니다" }
    }
}
