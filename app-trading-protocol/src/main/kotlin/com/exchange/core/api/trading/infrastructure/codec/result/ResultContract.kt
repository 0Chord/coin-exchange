package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_BATCH_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MAX_RESULT_EVENTS
import com.exchange.core.common.Quantity
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingMarketContext

internal class ResultContract(
    private val inputContractVersion: Int,
) : CompactResultValidation {
    override fun requireResult(value: MatchingResultEnvelope) {
        requireHeader(value)
        requireOrigins(value)
        value.events.forEach {
            require(it.marketId == value.stream.marketId && it.engineSequence > 0)
        }
        if (value.input.isCancellation || value.outcome == MatchingOutcome.EXPIRED) {
            require(inputContractVersion == 2)
            requireCancellationResult(value)
            return
        }
        requireSubmitEffects(value)
        requireSubmitEvents(value)
        requireSubmitOutcome(value)
    }

    private fun requireHeader(value: MatchingResultEnvelope) {
        require(value.formatVersion == inputContractVersion)
        require(value.resultSequence > 0 && value.input.dispatchSequence in 1..value.resultSequence)
        if (inputContractVersion == 1) require(value.input.dispatchSequence == value.resultSequence)
        val expired = value.outcome == MatchingOutcome.EXPIRED || value.reason == MatchingNotExecutedReason.EXPIRED
        if (expired) {
            require(inputContractVersion == 2 && value.input.order.timeInForce == TimeInForce.GTD && !value.input.isCancellation)
            val deadline = requireNotNull(value.input.order.expiresAtEpochMillis)
            require(requireNotNull(value.expiredAtEpochMillis) >= deadline)
        } else {
            require(value.expiredAtEpochMillis == null)
        }
        require(value.eventCount <= MAX_RESULT_EVENTS && value.effects.size <= MAX_RESULT_EVENTS + 1)
        require(value.engineSequenceBefore >= 0 && value.engineSequenceAfter >= value.engineSequenceBefore)
        requireContext(value.stream, value.input.context)
    }

    private fun requireOrigins(value: MatchingResultEnvelope) {
        val stream = dispatchStream(value.stream)
        requireOrigin(value.input, stream, value.input.context)
        value.effects.forEach {
            if (it.origin !== value.input) requireOrigin(it.origin, stream, value.input.context)
            require(!it.origin.isCancellation) { "result effect must contain an admission origin" }
            require(it.disposition != MatchingOrderDisposition.EXPIRED || value.outcome == MatchingOutcome.EXPIRED)
            val before = it.beforeQuantity
            val after = it.afterQuantity
            val initial = it.origin.order.quantity
            if (initial == null) {
                require(before == null && after == null && it.origin.order.orderType == OrderType.MARKET)
            } else {
                require(before != null && after != null && before.value > 0 && before <= initial)
                require(after.value >= 0 && after <= before)
            }
        }
    }

    private fun requireOrigin(
        input: FundsOrderDispatch,
        dispatchStream: FundsDispatchStream,
        context: TradingMarketContext,
    ) {
        require(input.inputContractVersion == inputContractVersion)
        require(input.stream == dispatchStream && OrderWireChecks.sameStreamMarket(input.context, context)) {
            "result original stream or context differs"
        }
        require(input.order.marketId == dispatchStream.marketId && input.reservation.marketId == dispatchStream.marketId)
        require(input.order.orderId == input.reservation.orderId && input.order.userId == input.reservation.userId)
        require(input.order.side == input.reservation.side && input.context.feePolicySnapshot == input.reservation.feePolicySnapshot)
    }

    private fun requireSubmitEffects(value: MatchingResultEnvelope) {
        val effects = value.effects
        require(effects.isNotEmpty() && effects.first().origin == value.input) { "result taker origin differs" }
        if (effects.size == 2) {
            require(effects[0].orderId != effects[1].orderId) { "duplicate result effect" }
        } else if (effects.size > 2) {
            require(effects.mapTo(HashSet(effects.size)) { it.orderId }.size == effects.size) { "duplicate result effect" }
        }
    }

    private fun requireSubmitEvents(value: MatchingResultEnvelope) {
        val fillOrKill = value.input.order.timeInForce == TimeInForce.FOK
        var fokRemaining = if (fillOrKill) requireNotNull(value.input.order.quantity).value else 0L
        value.events.forEach {
            when (it) {
                is TradeExecuted -> {
                    require(it.quantity.value > 0)
                    if (fillOrKill) {
                        require(it.quantity.value <= fokRemaining) { "FOK fills exceed the requested quantity" }
                        fokRemaining -= it.quantity.value
                    }
                }

                is OrderEnteredBook -> {
                    require(it.remainingQuantity.value > 0 && value.input.order.timeInForce != TimeInForce.FOK)
                }

                is LimitOrderTerminated -> {
                    requireLimitTermination(value, it, fokRemaining)
                }

                is MarketOrderTerminated -> {
                    require(value.input.order.orderType == OrderType.MARKET && it === value.events.last())
                    require(it.orderId == value.input.order.orderId && it.userId == value.input.order.userId)
                    require(value.effects.first().disposition == MatchingOrderDisposition.MARKET_TERMINATED)
                    requireMarketAmount(value, it)
                }

                else -> {
                    throw IllegalArgumentException("unsupported result event")
                }
            }
        }
    }

    private fun requireMarketAmount(
        value: MatchingResultEnvelope,
        terminal: MarketOrderTerminated,
    ) {
        val order = value.input.order
        val market = value.input.context.market
        val outOfRange = terminal.reason == MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE
        val reference = terminal.referencePrice
        if ((market.orderPolicy == null && market.rules == null) || order.side != Side.SELL || reference == null) {
            require(!outOfRange)
            return
        }
        val quantity = requireNotNull(order.quantity)
        market.requireExecutionUnits(reference, quantity)
        require(outOfRange == !market.acceptsOrderAmount(reference, quantity))
        if (outOfRange) {
            require(terminal.side == Side.SELL && value.eventCount == 1)
            require(terminal.executedQuantity.isZero() && terminal.executedQuoteAmount.isZero() && terminal.actualFee.isZero())
            require(terminal.remainingQuantity == quantity && terminal.unusedQuoteBudget == null)
            val effect = value.effects.single()
            require(effect.beforeQuantity == quantity && effect.afterQuantity == quantity)
        }
    }

    private fun requireLimitTermination(
        value: MatchingResultEnvelope,
        terminal: LimitOrderTerminated,
        fokRemaining: Long,
    ) {
        require(inputContractVersion == 2 && terminal === value.events.last())
        require(value.input.order.orderType == OrderType.LIMIT && value.input.order.timeInForce == terminal.timeInForce)
        require(terminal.orderId == value.input.order.orderId)
        val disposition =
            if (terminal is LimitFokTerminated) MatchingOrderDisposition.FOK_TERMINATED else MatchingOrderDisposition.IOC_TERMINATED
        require(value.effects.first().disposition == disposition)
        if (terminal is LimitFokTerminated) {
            val requested = requireNotNull(value.input.order.quantity)
            require(terminal.cancelledQuantity.value == fokRemaining) { "FOK fills differ from the terminal quantity" }
            require(
                (terminal.filledQuantity == requested && terminal.cancelledQuantity.isZero() && value.events.size > 1) ||
                    (terminal.filledQuantity.isZero() && terminal.cancelledQuantity == requested && value.events.size == 1),
            ) { "FOK result must fill all or cancel all" }
        }
    }

    private fun requireSubmitOutcome(value: MatchingResultEnvelope) {
        when (value.outcome) {
            MatchingOutcome.CANCELLED, MatchingOutcome.CANCEL_REJECTED, MatchingOutcome.EXPIRED -> {
                throw IllegalArgumentException("submit input contains a cancellation result")
            }

            MatchingOutcome.NOT_EXECUTED -> {
                require(value.reason != null && value.events.isEmpty() && value.effects.size == 1)
                require(value.engineSequenceAfter == value.engineSequenceBefore)
                val effect = value.effects.single()
                require(effect.disposition == MatchingOrderDisposition.NOT_EXECUTED)
                if (value.reason == MatchingNotExecutedReason.EXPIRED) {
                    require(effect.origin == value.input && effect.beforeQuantity == value.input.order.quantity)
                    require(effect.afterQuantity == effect.beforeQuantity)
                }
            }

            MatchingOutcome.MATCHED -> {
                requireMatched(value)
            }
        }
    }

    /** 범위 오류는 잘못된 입력으로 거절하고, 시퀀스 덧셈에서 오버플로가 나지 않게 한다. */
    private fun requireMatched(value: MatchingResultEnvelope) {
        require(value.reason == null && value.eventCount > 0)
        if (value.input.order.timeInForce == TimeInForce.FOK) {
            require(value.events.last() is LimitFokTerminated) { "FOK result requires a termination event" }
        }
        require(value.eventCount.toLong() <= Long.MAX_VALUE - value.engineSequenceBefore) { "result engine frontier overflows" }
        require(value.engineSequenceAfter == value.engineSequenceBefore + value.eventCount.toLong())
        require(value.effects.size == value.events.count { it is TradeExecuted } + 1)
        value.events.forEachIndexed { index, event ->
            require(event.engineSequence == value.engineSequenceBefore + index.toLong() + 1)
        }
    }

    /** 취소 사건과 대상 원본의 전송 구조만 대조한다. 금융·매칭 계산은 각 소유자가 검사한다. */
    private fun requireCancellationResult(value: MatchingResultEnvelope) {
        require(value.reason == null && value.eventCount == 1)
        require(value.engineSequenceBefore < Long.MAX_VALUE && value.engineSequenceAfter == value.engineSequenceBefore + 1)
        val event = value.events.single()
        require(event.engineSequence == value.engineSequenceAfter)
        when (value.outcome) {
            MatchingOutcome.EXPIRED -> {
                require(event is OrderCancelled && value.effects.size == 1 && !value.input.isCancellation)
                require(event.orderId == value.input.order.orderId && event.userId == value.input.order.userId)
                val effect = value.effects.single()
                require(effect.origin == value.input && effect.disposition == MatchingOrderDisposition.EXPIRED)
                require(effect.beforeQuantity == event.remainingQuantity && effect.afterQuantity == Quantity.ZERO)
            }

            MatchingOutcome.CANCELLED -> {
                require(event is OrderCancelled && value.effects.size == 1)
                require(event.orderId == value.input.order.orderId && event.userId == value.input.order.userId)
                val effect = value.effects.single()
                val cancel = requireNotNull(value.input.cancel)
                require(cancel.targetInputSequence == effect.origin.dispatchSequence)
                require(effect.origin.copy(dispatchSequence = value.input.dispatchSequence, cancel = cancel) == value.input) {
                    "result cancellation target origin differs"
                }
                require(effect.disposition == MatchingOrderDisposition.CANCELLED)
                require(effect.beforeQuantity == event.remainingQuantity && effect.afterQuantity == Quantity.ZERO)
            }

            MatchingOutcome.CANCEL_REJECTED -> {
                require(event is OrderCancelRejected && value.effects.isEmpty())
                require(event.orderId == value.input.order.orderId && event.userId == value.input.order.userId)
                require(event.reason == "order not found")
            }

            else -> {
                throw IllegalArgumentException("cancellation input contains a submit result")
            }
        }
    }

    fun requireConsecutiveResults(results: List<MatchingResultEnvelope>) {
        require(inputContractVersion == 2 && results.size in 2..MAX_BATCH_ENTRIES) { "invalid result batch size or contract" }
        val first = results.first()
        for (index in 1 until results.size) {
            val result = results[index]
            require(
                result.stream == first.stream && OrderWireChecks.sameStreamMarket(first.input.context, result.input.context) &&
                    result.resultSequence - 1 == results[index - 1].resultSequence,
            ) { "result batch must belong to one stream and advance consecutively" }
        }
    }

    fun dispatchStream(stream: MatchingResultStream): FundsDispatchStream =
        FundsDispatchStream(
            stream.fundsLineage,
            stream.matchingLineage,
            stream.marketId,
            stream.ownershipEpoch,
            stream.configurationVersion,
        )

    fun requireContext(
        stream: MatchingResultStream,
        context: TradingMarketContext,
    ) {
        require(stream.marketId == context.market.marketId) { "result market context differs" }
    }
}
