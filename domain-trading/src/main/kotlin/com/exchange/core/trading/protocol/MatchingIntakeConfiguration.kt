package com.exchange.core.trading.protocol

import com.exchange.core.common.MarketId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.protocol.capacity.ManifestSnapshotSize
import com.exchange.core.trading.protocol.capacity.OrderSizeProbe
import com.exchange.core.trading.protocol.capacity.PolicyOrderCapacity
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.exchange.core.trading.request.tradingTextBytes
import java.util.Collections

/** 전체 배치와 원본 context를 고정한다. 담당 부분의 위치로 전역 ordinal을 바꾸지 않는다. */
class MatchingIntakeConfiguration(
    topology: TradingRoleTopology,
    val declaration: TradingRoleDeclaration,
    val limits: MatchingIntakeLimits = MatchingIntakeLimits.defaults(topology, declaration),
    val inputContractVersion: Int = 1,
    val queryRetention: QueryRetentionConfiguration? = null,
    val archiveQueryEnabled: Boolean = false,
) {
    val manifest: TradingClusterManifest = topology.fundsManifest
    val assignments: List<TradingMarketAssignment> = topology.assignmentsInMarketOrder()
    private val owned = assignments.filter { it.matchingLineage == declaration.lineage }.associateBy { it.marketId }
    val markets: List<TradingMarketContext> =
        Collections.unmodifiableList(manifest.markets.filter { it.market.marketId in owned })
    private val contexts = markets.associateBy { it.market.marketId }
    private val streams =
        markets.associate { context ->
            val assignment = owned.getValue(context.market.marketId)
            context.market.marketId to
                FundsDispatchStream(
                    manifest.lineage,
                    declaration.lineage,
                    context.market.marketId,
                    assignment.ownershipEpoch,
                    manifest.marketStreamVersion(context.market.marketId),
                )
        }
    private val resultStreams =
        streams.mapValues { (_, stream) ->
            MatchingResultStream(
                stream.matchingLineage,
                stream.fundsLineage,
                stream.marketId,
                stream.ownershipEpoch,
                stream.configurationVersion,
            )
        }
    val snapshotByteUpperBound: Long

    init {
        require(inputContractVersion in 1..2) { "unsupported matching input contract" }
        require(!archiveQueryEnabled || (inputContractVersion == 2 && queryRetention == null))
        topology.validate(declaration, TradingServiceRole.MATCHING)
        validateQueryLimits()
        validateManifest()
        markets.forEach(::validateResultLimits)
        snapshotByteUpperBound = snapshotBound()
        require(snapshotByteUpperBound <= MAX_SNAPSHOT_BYTES) { "matching limits exceed snapshot bound" }
    }

    private fun validateQueryLimits() {
        queryRetention?.let { query ->
            require(query.marketLimits.keys == manifest.markets.map { it.market.marketId }.toSet()) {
                "query limits must cover exactly the registered markets"
            }
            for (context in markets) {
                require(
                    limits.maxSingleResultBytes <= minOf(query.maxBytes, query.marketLimits.getValue(context.market.marketId).maxBytes),
                ) {
                    "query budget cannot retain the largest matching result"
                }
            }
        }
    }

    private fun validateManifest() {
        require(limits.marketLimits.keys == streams.keys) { "matching limits must cover exactly the owned markets" }
        require(manifest.markets.size <= 128 && manifest.limits.maxIdentifierBytes >= 34)
        require(manifest.markets.size <= manifest.limits.maxMarkets)
        require(
            manifest.markets
                .flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }
                .distinct()
                .size <= manifest.limits.maxAssets,
        )
        for (context in manifest.markets) {
            require(context.feePolicySnapshot.productType == FeeProductType.SPOT)
            require(':' !in context.market.baseAssetId.value && ':' !in context.market.quoteAssetId.value)
            for (text in listOf(context.market.marketId.value, context.market.baseAssetId.value, context.market.quoteAssetId.value)) {
                require(tradingTextBytes(text) <= manifest.limits.maxIdentifierBytes)
            }
        }
        require(ManifestSnapshotSize.fits(manifest)) { "matching manifest exceeds snapshot-v1 bound" }
    }

    private fun validateResultLimits(context: TradingMarketContext) {
        val local = limits.marketLimits.getValue(context.market.marketId)
        require(limits.maxSingleResultBytes <= minOf(limits.maxResultBytes, local.maxResultBytes))
        val orderTypes = if (context.market.supportsMarketOrders()) OrderType.entries else listOf(OrderType.LIMIT)
        for (side in Side.entries) {
            for (orderType in orderTypes) {
                val maximal = maximumInput(context, side, orderType)
                requireRejectionFits(maximal)
                if (inputContractVersion == 2 && orderType == OrderType.LIMIT) requireCancellationFits(maximal)
            }
        }
    }

    fun requirePolicyCapacity() {
        require(inputContractVersion == 2)
        val capacity = PolicyOrderCapacity(manifest.limits.maxIdentifierBytes)
        for (context in markets) {
            val local = limits.marketLimits.getValue(context.market.marketId)
            require(capacity.active <= minOf(limits.maxActiveBytes, local.maxActiveBytes)) { "insufficient matching policy capacity" }
            for (side in Side.entries) {
                val limit = maximumInput(context, side, OrderType.LIMIT)
                requireRejectionFits(limit, PolicyOrderCapacity.POLICY_MARKET_BYTES)
                requireCancellationFits(limit, PolicyOrderCapacity.POLICY_BYTES)
            }
        }
    }

    private fun requireRejectionFits(
        maximal: FundsOrderDispatch,
        extraPerOrigin: Long = 0,
    ) {
        val rejected =
            MatchingResultEnvelope(
                resultStream(maximal.order.marketId),
                Long.MAX_VALUE,
                maximal,
                MatchingOutcome.NOT_EXECUTED,
                MatchingNotExecutedReason.RESULT_TOO_LARGE,
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                emptyList(),
                listOf(
                    MatchingOrderEffect(
                        maximal,
                        maximal.order.quantity,
                        maximal.order.quantity,
                        MatchingOrderDisposition.NOT_EXECUTED,
                    ),
                ),
            )
        require(
            rejected.canonicalBytes + 2 * extraPerOrigin <= limits.maxSingleResultBytes,
        ) { "matching result budget cannot retain the largest input rejection" }
        require(!exceedsResultBudget(rejected)) { "settlement query budget cannot retain an empty result" }
    }

    private fun requireCancellationFits(
        maximal: FundsOrderDispatch,
        extraPerOrigin: Long = 0,
    ) {
        val target =
            maximal.copy(
                dispatchSequence = Long.MAX_VALUE - 1,
                marketAdmissionSequence = Long.MAX_VALUE - 1,
                order = maximal.order.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = 1L),
            )
        val cancellation =
            target.copy(
                dispatchSequence = Long.MAX_VALUE,
                cancel =
                    FundsCancelDispatch(
                        TradingIdentifiers.cancel(manifest.lineage, Long.MAX_VALUE),
                        RequestToken(target.order.userId, Int.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE),
                        Long.MAX_VALUE,
                        target.dispatchSequence,
                    ),
            )
        val cancelled =
            MatchingResultEnvelope(
                resultStream(maximal.order.marketId),
                Long.MAX_VALUE,
                cancellation,
                MatchingOutcome.CANCELLED,
                null,
                Long.MAX_VALUE - 1,
                Long.MAX_VALUE,
                listOf(
                    OrderCancelled(
                        target.order.marketId,
                        Long.MAX_VALUE,
                        target.order.orderId,
                        target.order.userId,
                        requireNotNull(target.order.quantity),
                    ),
                ),
                listOf(
                    MatchingOrderEffect(
                        target,
                        target.order.quantity,
                        Quantity.ZERO,
                        MatchingOrderDisposition.CANCELLED,
                    ),
                ),
            )
        require(cancelled.canonicalBytes + 2 * extraPerOrigin <= limits.maxSingleResultBytes) {
            "matching result budget cannot retain the largest cancellation"
        }
    }

    private fun snapshotBound(): Long =
        try {
            Math.addExact(
                256L * 1_024 + Math.multiplyExact(manifest.markets.size.toLong(), 16_384),
                Math.addExact(
                    Math.multiplyExact(Math.addExact(limits.maxResultBytes, limits.maxActiveBytes), 8),
                    queryRetention?.let { Math.multiplyExact(it.maxBytes, 4L) } ?: 0L,
                ),
            )
        } catch (failure: ArithmeticException) {
            throw IllegalArgumentException("matching snapshot bound overflow", failure)
        }

    fun stream(marketId: MarketId): FundsDispatchStream = requireNotNull(streams[marketId]) { "unassigned matching market" }

    fun resultStream(marketId: MarketId): MatchingResultStream = requireNotNull(resultStreams[marketId]) { "unassigned matching market" }

    fun context(marketId: MarketId): TradingMarketContext = contexts.getValue(marketId)

    fun queryResultCharge(result: MatchingResultEnvelope): Long {
        if (queryRetention?.capabilityVersion != 2) return result.canonicalBytes
        val credit = SettlementFact.creditBytes(result, result.input.context.market)
        return maxOf(result.canonicalBytes, credit)
    }

    internal fun exceedsResultBudget(result: MatchingResultEnvelope): Boolean {
        if (result.canonicalBytes > limits.maxSingleResultBytes) return true
        if (archiveQueryEnabled) return SettlementFact.creditBytes(result, result.input.context.market) > SettlementFact.MAX_CANONICAL_BYTES
        val query = queryRetention ?: return false
        if (query.capabilityVersion != 2) return false
        val credit = SettlementFact.creditBytes(result, result.input.context.market)
        val localLimit = query.marketLimits.getValue(result.stream.marketId).maxBytes
        return credit > minOf(query.maxBytes, localLimit, SettlementFact.MAX_CANONICAL_BYTES)
    }

    internal fun matches(stream: FundsDispatchStream): Boolean = streams[stream.marketId] == stream

    internal fun matches(stream: MatchingResultStream): Boolean =
        streams[stream.marketId]?.let { resultStream(stream.marketId) == stream } == true

    private fun maximumInput(
        context: TradingMarketContext,
        side: Side,
        orderType: OrderType,
    ): FundsOrderDispatch {
        val probe = OrderSizeProbe(context.market)
        val order =
            OrderAdmissionInput(
                context.market.marketId,
                TradingIdentifiers.order(manifest.lineage, Long.MAX_VALUE),
                UserId("u".repeat(manifest.limits.maxIdentifierBytes)),
                side,
                orderType,
                if (orderType == OrderType.LIMIT) TimeInForce.GTC else TimeInForce.IOC,
                if (orderType == OrderType.LIMIT) probe.price else null,
                if (orderType == OrderType.MARKET && side == Side.BUY) null else probe.quantity,
                if (orderType == OrderType.MARKET && side == Side.BUY) probe.budget else null,
            )
        val reservation =
            reservationCalculator.open(
                market = context.market,
                orderId = order.orderId,
                userId = order.userId,
                side = order.side,
                price = order.price,
                quantity = order.quantity,
                feePolicySnapshot = context.feePolicySnapshot,
                orderType = order.orderType,
                quoteBudget = order.quoteBudget,
            )
        return FundsOrderDispatch(
            stream(order.marketId),
            Long.MAX_VALUE,
            Long.MAX_VALUE,
            Long.MAX_VALUE,
            order,
            reservation,
            context,
            inputContractVersion = inputContractVersion,
        )
    }

    override fun equals(other: Any?): Boolean =
        other is MatchingIntakeConfiguration && manifest == other.manifest && assignments == other.assignments && limits == other.limits &&
            declaration.serviceRole == other.declaration.serviceRole && declaration.lineage == other.declaration.lineage &&
            declaration.configurationVersion == other.declaration.configurationVersion &&
            declaration.markets == other.declaration.markets &&
            declaration.ownershipEpochs == other.declaration.ownershipEpochs && inputContractVersion == other.inputContractVersion &&
            queryRetention == other.queryRetention && archiveQueryEnabled == other.archiveQueryEnabled

    override fun hashCode(): Int =
        listOf(
            manifest,
            assignments,
            limits,
            declaration.lineage,
            declaration.markets,
            declaration.ownershipEpochs,
            inputContractVersion,
            queryRetention,
            archiveQueryEnabled,
        ).hashCode()

    companion object {
        private val reservationCalculator = OrderReservationCalculator(TradingFeeReserveCalculator())
        const val MAX_SNAPSHOT_BYTES: Long = 128L * 1_024 * 1_024
    }
}
