package com.exchange.core.benchmark

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.history.query.QueryRetentionLimits
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingIntakeStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.exchange.core.trading.runtime.TradingRoleAssembly
import com.exchange.core.trading.settlement.OrderSettlementCalculator
import com.exchange.core.trading.settlement.SettlementLedgerTransactions
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import java.time.Instant
import java.util.concurrent.TimeUnit

/** 한 번에 새 자금/매칭 상태를 열고 지정가 매도 N건과 시장가 매수 1건을 정산한다. */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
open class TradingRoundTripBenchmark {
    @Param("1", "8")
    var makers: Int = 1

    @Param("false", "true")
    var recoveryLedger: Boolean = false

    private val at = Instant.parse("2026-11-02T00:00:00Z")
    private val buyer = UserId("buyer")
    private val seller = UserId("seller")
    private val market = MarketDefinition(MarketId("A-QUOTE"), AssetId("A"), AssetId("QUOTE"), 0, marketOrderProtectionBps = 1000)
    private val fees = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate(0), FeeRate(10_000)))
    private val markets = listOf(TradingMarketContext(market, fees, 0))
    private val manifest =
        TradingClusterManifest(ClusterLineage(1, 2), "benchmark", "0".repeat(64), "1".repeat(64), 7, markets, TradingResourceLimits())
    private val lineage = ClusterLineage(3, 4)
    private val topology = TradingRoleTopology(manifest, listOf(TradingMarketAssignment(market.marketId, lineage, 1)))
    private val epochs = mapOf(market.marketId to 1L)
    private val fundsRole = TradingRoleDeclaration(TradingServiceRole.FUNDS, manifest.lineage, 7, markets, epochs)
    private val matchingRole = TradingRoleDeclaration(TradingServiceRole.MATCHING, lineage, 7, markets, epochs)
    private val intake = MatchingIntakeConfiguration(topology, matchingRole)
    private val limits = FundsDispatchLimits.defaults(manifest)
    private val stream = FundsDispatchConfiguration(topology, limits).stream(market.marketId)
    private val retention =
        QueryRetentionConfiguration(
            "benchmark",
            mapOf(market.marketId to QueryRetentionLimits(64, 262_144)),
            maxEntries = 64,
            maxBytes = 262_144,
            capabilityVersion = 2,
        )
    private val reserve = TradingFeeReserveCalculator()
    private val admission = OrderAdmissionCalculator(OrderReservationCalculator(reserve))
    private val settlement =
        OrderSettlementCalculator(
            OrderFillSettlementCalculator(TradingFeeCalculator(), reserve),
            OrderReservationCalculator(reserve),
            reserve,
            SettlementLedgerTransactions(),
        )

    @Benchmark
    fun settleMarketBuy(): BoundedFundingState {
        val funds =
            TradingRoleAssembly.funds(
                topology,
                fundsRole,
                admission,
                dispatchLimits = limits,
                queryRetention = if (recoveryLedger) retention else null,
                persistRecoveryLedger = recoveryLedger,
            )
        val matching = ReservedMatchingState(intake)
        funds.initialize(manifest)
        matching.initialize()
        funds.prepareDevelopmentBalance(OpeningBalance("seller-base", seller, market.baseAssetId, Amount(makers.toLong())), at, 1)
        funds.prepareDevelopmentBalance(OpeningBalance("buyer-quote", buyer, market.quoteAssetId, Amount(1000)), at, 2)
        funds.rotateEpoch(seller, 0, 0)
        funds.rotateEpoch(buyer, 0, 0)
        for (sequence in 1L..makers.toLong()) {
            execute(
                funds,
                matching,
                RequestToken(seller, 0, 1, sequence),
                OrderIntent(market.marketId, 7, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(1)),
                logPosition = 2 * sequence + 1,
            )
        }
        execute(
            funds,
            matching,
            RequestToken(buyer, 0, 1, 1),
            OrderIntent(
                market.marketId,
                7,
                Side.BUY,
                OrderType.MARKET,
                TimeInForce.IOC,
                null,
                null,
                quoteBudget = Amount(101L * makers + 1),
            ),
            logPosition = 2L * makers + 3,
        )
        val balance = funds.currentBalance(buyer, market.quoteAssetId)
        check(balance.available == Amount(1000 - 101L * makers) && balance.hold == Amount(0))
        check(funds.currentBalance(buyer, market.baseAssetId).available == Amount(makers.toLong()))
        check(funds.currentBalance(seller, market.quoteAssetId).available == Amount(100L * makers))
        if (recoveryLedger) {
            val issued = checkNotNull(funds.ledgerProgress()).issued
            check(issued == makers + 4L)
            check(checkNotNull(funds.readLedgerBatch(issued)).transactions.size == makers + 1)
        }
        return funds
    }

    private fun execute(
        funds: BoundedFundingState,
        matching: ReservedMatchingState,
        token: RequestToken,
        intent: OrderIntent,
        logPosition: Long,
    ) {
        val reply = funds.admit(token, intent, at, logPosition)
        check(reply is AdmissionReply.Recorded && reply.receipt.code == AdmissionCode.ACCEPTED)
        val sequence = checkNotNull(reply.receipt.marketAdmissionSequence)
        val dispatch = funds.pendingDispatch(stream, sequence, 1, 1_048_576).entries.single()
        val intake = matching.apply(dispatch)
        check(intake.status == MatchingIntakeStatus.APPLIED)
        val result = checkNotNull(intake.result)
        check(funds.applyMatchingResult(result, at, settlement, logPosition + 1).status == FundsResultStatus.APPLIED)
    }
}
