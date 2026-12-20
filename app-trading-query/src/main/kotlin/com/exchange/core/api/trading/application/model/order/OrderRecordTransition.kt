package com.exchange.core.api.trading.application.model.order

import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

class OrderRecordTransition(
    private val origin: OrderQueryRecord,
    private val previous: OrderQueryRecord,
    private val effect: MatchingOrderEffect,
    private val result: MatchingResultEnvelope,
    financial: Long,
) {
    private val financialThrough = maxOf(financial, previous.financialThrough ?: 0)

    fun project(): OrderQueryRecord {
        requireSameAdmission()
        if (effect.disposition == MatchingOrderDisposition.MARKET_TERMINATED) return marketTermination()
        if (effect.disposition == MatchingOrderDisposition.NOT_EXECUTED && origin.orderType == OrderType.MARKET) {
            return unexecutedMarketOrder()
        }

        val beforeQuantity = requireNotNull(effect.beforeQuantity).value
        val afterQuantity = requireNotNull(effect.afterQuantity).value
        require(beforeQuantity == (previous.remainingQuantity ?: previous.initialQuantity) && afterQuantity in 0..beforeQuantity)
        return when (effect.disposition) {
            MatchingOrderDisposition.CANCELLED, MatchingOrderDisposition.EXPIRED -> {
                cancel(beforeQuantity, afterQuantity)
            }

            MatchingOrderDisposition.NOT_EXECUTED -> {
                unexecutedLimitOrder(beforeQuantity, afterQuantity)
            }

            MatchingOrderDisposition.RESTING, MatchingOrderDisposition.TERMINAL -> {
                match(beforeQuantity, afterQuantity)
            }

            MatchingOrderDisposition.IOC_TERMINATED, MatchingOrderDisposition.FOK_TERMINATED -> {
                immediateTermination(
                    beforeQuantity,
                    afterQuantity,
                )
            }

            MatchingOrderDisposition.MARKET_TERMINATED -> {
                error("market termination was projected above")
            }
        }
    }

    private fun requireSameAdmission() {
        val originWithPreviousState =
            origin.copy(
                filledQuantity = previous.filledQuantity,
                remainingQuantity = previous.remainingQuantity,
                cancelledQuantity = previous.cancelledQuantity,
                notExecutedQuantity = previous.notExecutedQuantity,
                state = previous.state,
                resultStream = previous.resultStream,
                lastAffectedResultSequence = previous.lastAffectedResultSequence,
                financialThrough = previous.financialThrough,
                executedQuoteAmount = previous.executedQuoteAmount,
                actualFee = previous.actualFee,
                unusedQuoteBudget = previous.unusedQuoteBudget,
                terminationReason = previous.terminationReason,
                referencePrice = previous.referencePrice,
            )
        originWithPreviousState.requireSuccessorOf(previous)
    }

    private fun marketTermination(): OrderQueryRecord {
        val termination = result.events.last() as MarketOrderTerminated
        require(result.outcome == MatchingOutcome.MATCHED && origin.orderType == OrderType.MARKET)
        require(termination.orderId == effect.orderId && termination.userId == effect.userId && termination.side == effect.side)
        require(effect.beforeQuantity?.value == origin.initialQuantity && effect.afterQuantity == termination.remainingQuantity)
        val sellCompleted = effect.side == Side.SELL && termination.remainingQuantity?.isZero() == true
        return origin.copy(
            filledQuantity = termination.executedQuantity.value,
            remainingQuantity = if (effect.side == Side.BUY) null else 0L,
            cancelledQuantity = termination.remainingQuantity?.value ?: 0L,
            state = if (sellCompleted) OrderQueryOrderState.FILLED else OrderQueryOrderState.TERMINATED,
            resultStream = result.stream,
            lastAffectedResultSequence = result.resultSequence,
            financialThrough = financialThrough,
            executedQuoteAmount = termination.executedQuoteAmount.value,
            actualFee = termination.actualFee.value,
            unusedQuoteBudget = termination.unusedQuoteBudget?.value,
            terminationReason = termination.reason,
            referencePrice = termination.referencePrice?.value,
        )
    }

    private fun unexecutedMarketOrder(): OrderQueryRecord {
        require(result.outcome == MatchingOutcome.NOT_EXECUTED)
        require(effect.beforeQuantity?.value == origin.initialQuantity && effect.afterQuantity == effect.beforeQuantity)
        return origin.copy(
            remainingQuantity = if (origin.side == Side.BUY) null else 0L,
            notExecutedQuantity = origin.initialQuantity ?: 0L,
            state = OrderQueryOrderState.NOT_EXECUTED,
            resultStream = result.stream,
            lastAffectedResultSequence = result.resultSequence,
            financialThrough = financialThrough,
            executedQuoteAmount = 0,
            actualFee = 0,
            unusedQuoteBudget = origin.quoteBudget,
        )
    }

    private fun cancel(
        beforeQuantity: Long,
        afterQuantity: Long,
    ): OrderQueryRecord {
        val expired = effect.disposition == MatchingOrderDisposition.EXPIRED
        val expectedOutcome = if (expired) MatchingOutcome.EXPIRED else MatchingOutcome.CANCELLED
        require(result.outcome == expectedOutcome && afterQuantity == 0L)
        if (expired) {
            require(previous.state == OrderQueryOrderState.RESTING || previous.state == OrderQueryOrderState.PARTIALLY_FILLED)
            require(requireNotNull(result.expiredAtEpochMillis) >= requireNotNull(origin.expiresAtEpochMillis))
        }
        return limitResult(
            state = if (expired) OrderQueryOrderState.EXPIRED else OrderQueryOrderState.CANCELLED,
            filled = previous.filledQuantity,
            cancelled = beforeQuantity,
        )
    }

    private fun unexecutedLimitOrder(
        beforeQuantity: Long,
        afterQuantity: Long,
    ): OrderQueryRecord {
        require(
            result.outcome == MatchingOutcome.NOT_EXECUTED &&
                beforeQuantity == origin.initialQuantity && beforeQuantity == afterQuantity,
        )
        val expired = result.reason == MatchingNotExecutedReason.EXPIRED
        if (expired) require(requireNotNull(result.expiredAtEpochMillis) >= requireNotNull(origin.expiresAtEpochMillis))
        return limitResult(
            state = if (expired) OrderQueryOrderState.EXPIRED else OrderQueryOrderState.NOT_EXECUTED,
            cancelled = if (expired) beforeQuantity else 0L,
            notExecuted = if (expired) 0L else beforeQuantity,
        )
    }

    private fun match(
        beforeQuantity: Long,
        afterQuantity: Long,
    ): OrderQueryRecord {
        require(result.outcome == MatchingOutcome.MATCHED)
        require((effect.disposition == MatchingOrderDisposition.TERMINAL) == (afterQuantity == 0L))
        val filled = Math.addExact(previous.filledQuantity, Math.subtractExact(beforeQuantity, afterQuantity))
        val state =
            when {
                afterQuantity == 0L -> OrderQueryOrderState.FILLED
                filled > 0L -> OrderQueryOrderState.PARTIALLY_FILLED
                else -> OrderQueryOrderState.RESTING
            }
        return limitResult(state = state, filled = filled, remaining = afterQuantity)
    }

    private fun immediateTermination(
        beforeQuantity: Long,
        afterQuantity: Long,
    ): OrderQueryRecord {
        val termination = result.events.last() as LimitOrderTerminated
        val timeInForce =
            if (effect.disposition == MatchingOrderDisposition.FOK_TERMINATED) TimeInForce.FOK else TimeInForce.IOC
        require(
            result.outcome == MatchingOutcome.MATCHED && origin.orderType == OrderType.LIMIT &&
                origin.timeInForce == timeInForce && termination.timeInForce == timeInForce &&
                previous.state == OrderQueryOrderState.MATCHING_PENDING,
        )
        require(termination.orderId == effect.orderId && beforeQuantity == origin.initialQuantity)
        require(afterQuantity == termination.cancelledQuantity.value)
        val filled = termination.filledQuantity.value
        val cancelled = termination.cancelledQuantity.value
        require(filled == beforeQuantity - cancelled)
        return limitResult(
            state = if (cancelled == 0L) OrderQueryOrderState.FILLED else OrderQueryOrderState.TERMINATED,
            filled = filled,
            cancelled = cancelled,
        )
    }

    private fun limitResult(
        state: OrderQueryOrderState,
        filled: Long = 0,
        remaining: Long = 0,
        cancelled: Long = 0,
        notExecuted: Long = 0,
    ): OrderQueryRecord =
        origin.copy(
            filledQuantity = filled,
            remainingQuantity = remaining,
            cancelledQuantity = cancelled,
            notExecutedQuantity = notExecuted,
            state = state,
            resultStream = result.stream,
            lastAffectedResultSequence = result.resultSequence,
            financialThrough = financialThrough,
        )
}
