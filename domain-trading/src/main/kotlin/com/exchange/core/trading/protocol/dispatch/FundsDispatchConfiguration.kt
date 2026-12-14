package com.exchange.core.trading.protocol.dispatch

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.tradingTextBytes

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
            val minimum =
                OrderAdmissionInput(
                    context.market.marketId,
                    TradingIdentifiers.order(manifest.lineage, 1),
                    UserId("u"),
                    Side.BUY,
                    OrderType.LIMIT,
                    TimeInForce.GTC,
                    Price(context.market.priceTick),
                    Quantity(context.market.quantityStep),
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
                            quoteBudget = Amount(1),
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
        // 자금 전용 포맷이 재사용하는 manifest-v1의 실제 표현 한도를 먼저 결속한다.
        require(manifest.markets.size <= 128 && manifestBytes(manifest) <= 3_072L) {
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

    fun stream(marketId: MarketId): FundsDispatchStream = requireNotNull(streams[marketId]) { "unregistered dispatch market" }

    internal fun context(marketId: MarketId): TradingMarketContext = requireNotNull(contexts[marketId]) { "unregistered dispatch market" }

    internal fun matches(stream: FundsDispatchStream): Boolean = streams[stream.marketId] == stream

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchConfiguration && manifest == other.manifest && assignments == other.assignments && limits == other.limits &&
            inputContractVersion == other.inputContractVersion && queryRetention == other.queryRetention

    override fun hashCode(): Int = listOf(manifest, assignments, limits, inputContractVersion, queryRetention).hashCode()

    companion object {
        const val MAX_SNAPSHOT_BYTES: Long = 128L * 1_024 * 1_024

        private fun manifestBytes(manifest: TradingClusterManifest): Long {
            // magic/버전·lineage·고정 수치·문자열 길이 prefix·목록 수를 합한 v1 고정폭이다.
            var bytes =
                120L + tradingTextBytes(manifest.algorithmId) +
                    tradingTextBytes(manifest.executionArtifactSha256) + tradingTextBytes(manifest.schemaSha256)
            for (context in manifest.markets) {
                bytes =
                    Math.addExact(
                        bytes,
                        68L + tradingTextBytes(context.market.marketId.value) +
                            tradingTextBytes(context.market.baseAssetId.value) + tradingTextBytes(context.market.quoteAssetId.value) +
                            tradingTextBytes(context.feePolicySnapshot.productType.name) +
                            tradingTextBytes(context.feePolicySnapshot.feeTier.name),
                    )
            }
            if (manifest.configurationMarkets.size > 1 || manifest.configuredAssetScales.isNotEmpty()) {
                bytes += 8
                for ((_, markets) in manifest.configurationMarkets) {
                    bytes += 12
                    for (market in markets) bytes += 4 + tradingTextBytes(market.value)
                }
                for (asset in manifest.configuredAssetScales.keys) bytes += 8 + tradingTextBytes(asset.value)
            }
            return bytes
        }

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
            // Inbox v1은 모든 문자열·숫자와 384-byte 최초 응답 슬롯을 이미 계산한다.
            // 두 배의 여유로 저장 형식의 enum 문자열과 행 구분 비용을 포함한다.
            bound = Math.addExact(bound, Math.multiplyExact(base.maxInboxBytes, 2L))
            bound = Math.addExact(bound, Math.multiplyExact(base.maxPreparationBytes, 4L))
            // 두 보존 예산 모두 주문·예약·정책의 전체 문자열을 포함한다.
            // 네 배의 여유로 enum 문자열·예약 blob·목록 구분 비용을 포함한다.
            bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxActiveBytes, 4L))
            bound = Math.addExact(bound, Math.multiplyExact(dispatch.maxDispatchBytes, 4L))
            if (inputContractVersion == 2) {
                // 활성 최초 원본과 미완료 취소의 종료 근거는 기존 전달/금융 예산과 별도로 보존한다.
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
