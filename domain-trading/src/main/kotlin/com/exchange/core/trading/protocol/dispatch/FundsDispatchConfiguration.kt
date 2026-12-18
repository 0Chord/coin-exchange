package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.protocol.capacity.ManifestSnapshotSize
import com.exchange.core.trading.protocol.capacity.OrderSizeProbe
import com.exchange.core.trading.protocol.capacity.PolicyOrderCapacity
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleTopology

/** 기존 금융 manifest와 별도로 결속한다. 통합 manifest-v1의 직렬화는 바꾸지 않는다. */
class FundsDispatchConfiguration(
    topology: TradingRoleTopology,
    val limits: FundsDispatchLimits = FundsDispatchLimits.defaults(topology.fundsManifest),
    val inputContractVersion: Int = 1,
    val queryRetention: QueryRetentionConfiguration? = null,
) {
    val manifest: TradingClusterManifest = topology.fundsManifest
    val assignments: List<TradingMarketAssignment> = topology.assignmentsInMarketOrder()
    private val contexts = manifest.markets.associateBy { it.market.marketId }
    internal val settlementRetention = queryRetention?.settlementRetention()
    private val streams =
        assignments.associate {
            it.marketId to
                FundsDispatchStream(
                    manifest.lineage,
                    it.matchingLineage,
                    it.marketId,
                    it.ownershipEpoch,
                    manifest.marketStreamVersion(it.marketId),
                )
        }

    /** codec의 고정 128MiB보다 작게 보수적으로 산정한 모든 정상 상태의 저장 상한이다. */
    val snapshotByteUpperBound: Long

    init {
        require(inputContractVersion in 1..2) { "unsupported funds input contract" }
        require(limits.marketLimits.keys == contexts.keys) { "dispatch limits must cover exactly the registered markets" }
        queryRetention?.let {
            require(it.marketLimits.keys == contexts.keys) { "query limits must cover exactly the registered markets" }
        }
        for (context in manifest.markets) {
            val probe = OrderSizeProbe(context.market)
            val minimum =
                OrderAdmissionInput(
                    context.market.marketId,
                    TradingIdentifiers.order(manifest.lineage, 1),
                    UserId("u"),
                    Side.BUY,
                    OrderType.LIMIT,
                    TimeInForce.GTC,
                    probe.price,
                    probe.quantity,
                )
            queryRetention?.let { query ->
                val maximal =
                    minimum.copy(
                        userId =
                            UserId("u".repeat(manifest.limits.maxIdentifierBytes)),
                    )
                val maximalInputs = mutableListOf(maximal, maximal.copy(side = Side.SELL))
                if (inputContractVersion == 2) {
                    val gtd = maximal.copy(timeInForce = TimeInForce.GTD, expiresAtEpochMillis = 1L)
                    maximalInputs.add(gtd)
                    maximalInputs.add(gtd.copy(side = Side.SELL))
                }
                if (context.market.supportsMarketOrders()) {
                    maximalInputs.add(
                        maximal.copy(
                            orderType = OrderType.MARKET,
                            timeInForce = TimeInForce.IOC,
                            price = null,
                            quantity = null,
                            quoteBudget = probe.budget,
                        ),
                    )
                    maximalInputs.add(
                        maximal.copy(
                            side = Side.SELL,
                            orderType = OrderType.MARKET,
                            timeInForce = TimeInForce.IOC,
                            price = null,
                        ),
                    )
                }
                val maximumCharge = maximalInputs.maxOf { order -> FundsDispatchCharge.dispatch(order, context) }
                require(maximumCharge <= minOf(query.maxBytes, query.marketLimits.getValue(context.market.marketId).maxBytes)) {
                    "query admission budget cannot retain the largest admission"
                }
            }
            val local = limits.marketLimits.getValue(context.market.marketId)
            val minimumActive =
                minOf(FundsDispatchCharge.active(minimum, context), FundsDispatchCharge.active(minimum.copy(side = Side.SELL), context))
            val minimumDispatch =
                minOf(FundsDispatchCharge.dispatch(minimum, context), FundsDispatchCharge.dispatch(minimum.copy(side = Side.SELL), context))
            require(minimumActive <= minOf(local.maxActiveBytes, limits.maxActiveBytes)) {
                "active budget cannot retain even one minimum order"
            }
            require(minimumDispatch <= minOf(local.maxDispatchBytes, limits.maxDispatchBytes)) {
                "dispatch budget cannot retain even one minimum order"
            }
        }
        require(manifest.markets.size <= 128 && ManifestSnapshotSize.fits(manifest)) {
            "funds manifest exceeds the snapshot-v1 format bound"
        }
        snapshotByteUpperBound =
            try {
                Math.addExact(
                    snapshotBound(manifest.limits, limits, inputContractVersion),
                    Math.multiplyExact(Math.addExact(queryRetention?.maxBytes ?: 0, settlementRetention?.maxBytes ?: 0), 4L),
                )
            } catch (failure: ArithmeticException) {
                throw IllegalArgumentException("funds limits overflow the snapshot size bound", failure)
            }
        require(snapshotByteUpperBound <= MAX_SNAPSHOT_BYTES) { "funds limits exceed the snapshot size bound" }
    }

    fun requirePolicyCapacity(maxReadBytes: Long) {
        require(inputContractVersion == 2)
        val capacity = PolicyOrderCapacity(manifest.limits.maxIdentifierBytes)
        require(maxReadBytes >= capacity.cancellation) { "delivery reader cannot load a cancellation with policy terms" }
        for ((marketId, local) in limits.marketLimits) {
            require(capacity.active <= minOf(local.maxActiveBytes, limits.maxActiveBytes)) { "insufficient policy reservation capacity" }
            require(capacity.cancellation <= minOf(local.maxDispatchBytes, limits.maxDispatchBytes)) {
                "dispatch budget cannot retain a cancellation with policy terms"
            }
            queryRetention?.let { query ->
                require(capacity.admission <= minOf(query.maxBytes, query.marketLimits.getValue(marketId).maxBytes)) {
                    "query budget cannot retain the original policy terms"
                }
            }
        }
    }

    fun stream(marketId: MarketId): FundsDispatchStream = requireNotNull(streams[marketId]) { "unregistered dispatch market" }

    internal fun context(marketId: MarketId): TradingMarketContext = requireNotNull(contexts[marketId]) { "unregistered dispatch market" }

    internal fun matches(stream: FundsDispatchStream): Boolean = streams[stream.marketId] == stream

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchConfiguration && manifest == other.manifest && assignments == other.assignments && limits == other.limits &&
            inputContractVersion == other.inputContractVersion && queryRetention == other.queryRetention

    override fun hashCode(): Int = listOf(manifest, assignments, limits, inputContractVersion, queryRetention).hashCode()

    companion object {
        const val MAX_SNAPSHOT_BYTES: Long = 128L * 1_024 * 1_024

        private fun snapshotBound(
            base: TradingResourceLimits,
            dispatch: FundsDispatchLimits,
            inputContractVersion: Int,
        ): Long {
            fun product(
                count: Int,
                bytes: Long,
            ) = Math.multiplyExact(count.toLong(), bytes)
            var bound = 256L * 1_024
            bound = Math.addExact(bound, Math.multiplyExact(base.maxInboxBytes, 2L))
            bound = Math.addExact(bound, Math.multiplyExact(base.maxPreparationBytes, 4L))
            bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxActiveBytes, 4L))
            bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxDispatchBytes, 4L))
            if (inputContractVersion == 2) {
                bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxActiveBytes, 2L))
                bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxDispatchBytes, 2L))
            }
            bound = Math.addExact(bound, product(base.maxBalanceKeys, 4L * base.maxIdentifierBytes + 128))
            bound = Math.addExact(bound, product(base.maxAccounts, base.maxIdentifierBytes + 32L))
            bound = Math.addExact(bound, product(base.maxChannels, base.maxIdentifierBytes + 128L))
            bound = Math.addExact(bound, product(base.maxAssets, base.maxIdentifierBytes + 1_024L))
            return Math.addExact(bound, product(base.maxMarkets, 4_096L))
        }
    }
}
