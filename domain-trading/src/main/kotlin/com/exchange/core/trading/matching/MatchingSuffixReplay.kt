package com.exchange.core.trading.matching

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.matching.engine.BoundedSubmitPreparation
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.RestingOrderSnapshot
import com.exchange.core.order.Side
import com.exchange.core.trading.protocol.MatchingInputValidation
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.MatchingStreamRecovery
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultCharge
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

internal class MatchingSuffixReplay(
    private val configuration: MatchingIntakeConfiguration,
) {
    /** 현재 주문장에서 미정산 suffix를 되감아 각 결과를 다시 계산한다. 외부 자금이나 실제 실행 owner는 변경하지 않는다. */
    fun validateSuffix(
        row: MatchingStreamRecovery,
        book: List<RestingOrderSnapshot>,
        active: Map<Pair<MarketId, OrderId>, FundsOrderDispatch>,
    ) {
        val remaining = book.associate { it.orderId to it.remainingQuantity }.toMutableMap()
        val origins = active.filterKeys { it.first == row.stream.marketId }.mapKeys { it.key.second }.toMutableMap()
        rewind(row, remaining, origins)
        val engine = restoreSettledBook(row, remaining, origins)
        replay(row, engine, origins)
        require(engine.restingOrders(row.stream.marketId) == book)
    }

    private fun rewind(
        row: MatchingStreamRecovery,
        remaining: MutableMap<OrderId, Quantity>,
        origins: MutableMap<OrderId, FundsOrderDispatch>,
    ) {
        for (result in row.outstanding.asReversed()) {
            if (result.input.isCancellation || result.outcome == MatchingOutcome.EXPIRED) {
                require(result.input.order.orderId !in remaining) { "removed or rejected target remains active" }
                if (result.outcome != MatchingOutcome.CANCEL_REJECTED) {
                    val effect = result.effects.single()
                    remaining[effect.orderId] = requireNotNull(effect.beforeQuantity)
                    origins[effect.orderId] = effect.origin
                }
                continue
            }
            if (result.outcome == MatchingOutcome.NOT_EXECUTED) {
                require(result.input.order.orderId !in remaining)
                continue
            }
            for (effect in result.effects) {
                if (effect.disposition == MatchingOrderDisposition.RESTING) {
                    require(remaining[effect.orderId] == effect.afterQuantity && origins[effect.orderId] == effect.origin) {
                        "matching recovery effect tail differs"
                    }
                } else {
                    require(effect.orderId !in remaining) { "terminal matching effect remains active" }
                }
            }
            val taker = result.effects.first()
            remaining.remove(taker.orderId)
            origins.remove(taker.orderId)
            for (effect in result.effects.drop(1)) {
                remaining[effect.orderId] = requireNotNull(effect.beforeQuantity)
                origins[effect.orderId] = effect.origin
            }
        }
    }

    private fun restoreSettledBook(
        row: MatchingStreamRecovery,
        remaining: Map<OrderId, Quantity>,
        origins: Map<OrderId, FundsOrderDispatch>,
    ): MatchingEngine {
        val prefixOrigins = origins.values.toList()
        val settledAdmissions =
            Math.subtractExact(
                row.lastSourceMarketAdmissionSequence,
                row.outstanding.count { it.dispatchedInput?.isCancellation == false }.toLong(),
            )
        require(prefixOrigins.map { it.dispatchSequence }.distinct().size == prefixOrigins.size) {
            "matching recovery prefix input identity differs"
        }
        require(prefixOrigins.map { it.marketAdmissionSequence }.distinct().size == prefixOrigins.size) {
            "matching recovery prefix admission identity differs"
        }
        val beforeOrders =
            prefixOrigins
                .sortedWith(
                    compareBy<FundsOrderDispatch> { if (it.order.side == Side.BUY) 0 else 1 }
                        .thenComparator { left, right ->
                            if (left.order.side == Side.BUY) {
                                requireNotNull(right.order.price).compareTo(requireNotNull(left.order.price))
                            } else {
                                requireNotNull(left.order.price).compareTo(requireNotNull(right.order.price))
                            }
                        }.thenBy { it.marketAdmissionSequence },
                ).map { origin ->
                    require(origin.dispatchSequence <= row.settledDispatchThrough)
                    require(origin.marketAdmissionSequence <= settledAdmissions) { "matching recovery prefix admission is not issued" }
                    MatchingCheckpoint.Order(
                        origin.order.orderId,
                        origin.order.userId,
                        origin.order.side,
                        requireNotNull(origin.order.price),
                        requireNotNull(origin.order.quantity),
                        remaining.getValue(origin.order.orderId),
                    )
                }
        val engine = MatchingEngine()
        if (row.settledEngineSequence == 0L) {
            require(beforeOrders.isEmpty())
        } else {
            engine.restoreActiveCheckpoint(
                MatchingCheckpoint(listOf(MatchingCheckpoint.Market(row.stream.marketId, row.settledEngineSequence, beforeOrders))),
            )
        }
        return engine
    }

    private fun replay(
        row: MatchingStreamRecovery,
        engine: MatchingEngine,
        origins: MutableMap<OrderId, FundsOrderDispatch>,
    ) {
        var expiryFloor = 0L
        for (result in row.outstanding) {
            val expiredAt = result.expiredAtEpochMillis
            if (expiredAt != null) {
                require(expiredAt >= expiryFloor) { "matching recovery expiry time regressed" }
                expiryFloor = expiredAt
            }
            val expiration = result.outcome == MatchingOutcome.EXPIRED
            if (expiration) {
                val next =
                    origins.values.asSequence().filter { it.order.expiresAtEpochMillis != null }.minWithOrNull(
                        MatchingProgress.expirationOrder,
                    )
                require(next == result.input) { "matching recovery expiry is not the next due order" }
            } else if (expiryFloor > 0L) {
                require(origins.values.none { origin -> origin.order.expiresAtEpochMillis?.let { it <= expiryFloor } == true }) {
                    "matching recovery applied an input before clearing due orders"
                }
            }
            if (result.input.isCancellation || expiration) {
                val command =
                    if (expiration) {
                        MatchingInputValidation.expirationCommand(result.input)
                    } else {
                        MatchingInputValidation.cancelCommand(result.input)
                    }
                val plan = engine.prepareCancel(command)
                require(plan.events == result.events) { "matching recovery removal differs from its book prefix" }
                if (result.outcome != MatchingOutcome.CANCEL_REJECTED) {
                    val effect = result.effects.single()
                    require(origins[effect.orderId] == effect.origin) { "matching recovery cancellation origin differs" }
                    origins.remove(effect.orderId)
                } else {
                    require(result.input.order.orderId !in origins)
                }
                engine.apply(plan)
                if (result.outcome != MatchingOutcome.CANCEL_REJECTED) {
                    engine.releaseTerminalOrderIdentity(row.stream.marketId, result.input.order.orderId)
                }
                continue
            }
            if (result.outcome == MatchingOutcome.NOT_EXECUTED) {
                if (result.reason != MatchingNotExecutedReason.EXPIRED) validateRejection(result, engine, origins)
                continue
            }
            val plan = engine.prepareSubmit(MatchingInputValidation.command(result.input))
            require(plan.events == result.events) { "matching recovery result does not match its book prefix" }
            val expected = effects(result.input, plan, origins::get)
            require(expected == result.effects) { "matching recovery effects differ" }
            engine.apply(plan)
            for (effect in expected) {
                if (effect.disposition == MatchingOrderDisposition.RESTING) {
                    origins[effect.orderId] = effect.origin
                } else {
                    origins.remove(effect.orderId)
                }
                if (effect.disposition == MatchingOrderDisposition.TERMINAL ||
                    effect.disposition == MatchingOrderDisposition.MARKET_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.IOC_TERMINATED ||
                    effect.disposition == MatchingOrderDisposition.FOK_TERMINATED
                ) {
                    engine.releaseTerminalOrderIdentity(row.stream.marketId, effect.orderId)
                }
            }
        }
    }

    private fun validateRejection(
        result: MatchingResultEnvelope,
        engine: MatchingEngine,
        origins: Map<OrderId, FundsOrderDispatch>,
    ) {
        val limit = minOf(configuration.limits.maxResultEvents.toLong(), configuration.limits.maxSingleResultBytes / 32).toInt()
        val prepared = engine.prepareSubmitBounded(MatchingInputValidation.command(result.input), limit)
        require(prepared !is BoundedSubmitPreparation.SequenceExhausted) { "exhausted input cannot issue a rejection result" }
        val plan = (prepared as? BoundedSubmitPreparation.Prepared)?.plan
        val candidate =
            plan?.let {
                MatchingResultEnvelope(
                    result.stream,
                    result.resultSequence,
                    result.input,
                    MatchingOutcome.MATCHED,
                    null,
                    result.engineSequenceBefore,
                    it.lastEngineSequence,
                    it.events,
                    effects(result.input, it, origins::get),
                )
            }
        val tooLarge = candidate == null || configuration.exceedsResultBudget(candidate)
        if (result.reason == MatchingNotExecutedReason.RESULT_TOO_LARGE) {
            require(tooLarge) { "result-too-large rejection fits the permanent budget" }
            return
        }
        require(!tooLarge) { "active-order rejection conceals an oversized result" }
        val removed = candidate.effects.drop(1).filter { it.disposition == MatchingOrderDisposition.TERMINAL }
        val add = candidate.effects.first().disposition == MatchingOrderDisposition.RESTING
        val afterCount = origins.size.toLong() - removed.size + (if (add) 1 else 0)
        var afterBytes = 0L
        for (origin in origins.values) afterBytes = Math.addExact(afterBytes, MatchingResultCharge.active(origin))
        for (effect in removed) afterBytes = Math.subtractExact(afterBytes, MatchingResultCharge.active(effect.origin))
        if (add) afterBytes = Math.addExact(afterBytes, MatchingResultCharge.active(result.input))
        val local = configuration.limits.marketLimits.getValue(result.input.stream.marketId)
        var otherCount = 0L
        var otherBytes = 0L
        for ((market, limits) in configuration.limits.marketLimits) {
            if (market != result.input.stream.marketId) {
                otherCount = Math.addExact(otherCount, minOf(limits.maxActiveOrders, configuration.limits.maxActiveOrders).toLong())
                otherBytes = Math.addExact(otherBytes, minOf(limits.maxActiveBytes, configuration.limits.maxActiveBytes))
            }
        }
        // 서로 다른 정산 frontier의 snapshot만으로 다른 마켓의 당시 점유를 알아낼 수는 없다.
        // 로컬 초과를 확인하거나, 고정된 다른 마켓 한도상 공통 초과가 가능한지까지만 검사한다.
        require(
            afterCount > local.maxActiveOrders || afterBytes > local.maxActiveBytes ||
                afterCount > configuration.limits.maxActiveOrders - otherCount ||
                afterBytes > configuration.limits.maxActiveBytes - otherBytes,
        ) { "active-order rejection cannot exceed configured capacity" }
    }
}
