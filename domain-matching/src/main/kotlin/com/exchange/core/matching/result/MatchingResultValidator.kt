package com.exchange.core.matching.result

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedLimitOrder
import com.exchange.core.matching.command.ValidatedMarketBuyOrder
import com.exchange.core.matching.command.ValidatedMarketOrder
import com.exchange.core.matching.command.ValidatedMarketSellOrder
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side

/** 명령과 이벤트만으로 순번의 연속성, 수량·예산 보존과 체결 가격을 검증한다. */
object MatchingResultValidator {
    /** 모듈 내부 전용 결과 생성자를 공개하지 않고 임시 결과를 검사한다. */
    fun validateCompleteResult(
        commandId: String,
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        validateCompleteResult(
            MatchingCommandResult(commandId, command, expectedEventCount, firstEngineSequence, lastEngineSequence, events),
        )
    }

    /** 완전성만 검증하며, 명령·결과·중복 식별자는 보관하지 않는다. */
    fun validateCompleteResult(result: MatchingCommandResult) {
        requireCommandId(result.commandId)
        validateCompleteEvents(
            result.command,
            result.expectedEventCount,
            result.firstEngineSequence,
            result.lastEngineSequence,
            result.events,
        )
    }

    internal fun validatePlanResult(
        commandId: String,
        command: MatchingCommand,
        events: List<MatchingEvent>,
    ) {
        requireCommandId(commandId)
        validateCompleteEvents(command, events.size, events.first().engineSequence, events.last().engineSequence, events)
    }

    private fun requireCommandId(commandId: String) {
        requireResult(commandId.isNotBlank(), "내부 명령 ID가 비어 있습니다")
    }

    /** 검증 중 내용이 바뀌지 않는 이벤트 목록을 복사 없이 검사한다. */
    fun validateCompleteEvents(
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        validateEventSequence(command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        when (command) {
            is SubmitOrderCommand -> {
                if (command.orderType == OrderType.MARKET) {
                    validateMarketSubmit(command, events)
                } else {
                    validateLimitSubmit(command, events)
                }
            }

            is CancelOrderCommand -> {
                validateCancel(command, events)
            }
        }
    }

    internal fun validateMarketEvents(
        command: SubmitOrderCommand,
        marketOrder: ValidatedMarketOrder,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        validateEventSequence(command, expectedEventCount, firstEngineSequence, lastEngineSequence, events)
        validateMarketSubmit(command, events, marketOrder)
    }

    private fun validateEventSequence(
        command: MatchingCommand,
        expectedEventCount: Int,
        firstEngineSequence: Long,
        lastEngineSequence: Long,
        events: List<MatchingEvent>,
    ) {
        requireResult(expectedEventCount > 0 && events.size == expectedEventCount, "전체 이벤트 개수가 다릅니다")
        requireResult(firstEngineSequence > 0 && lastEngineSequence >= firstEngineSequence, "이벤트 순번 범위가 잘못됐습니다")
        requireResult(
            exactAdd(firstEngineSequence, expectedEventCount.toLong() - 1) == lastEngineSequence,
            "이벤트 개수와 순번 범위가 다릅니다",
        )
        events.forEachIndexed { index, event ->
            requireResult(event.marketId == command.marketId, "다른 마켓의 이벤트입니다")
            requireResult(event.engineSequence == exactAdd(firstEngineSequence, index.toLong()), "이벤트 순서가 연속되지 않습니다")
        }
    }

    private fun validateLimitSubmit(
        command: SubmitOrderCommand,
        events: List<MatchingEvent>,
    ) {
        val limitOrder = validatedLimitOrder(command)
        requireResult(!limitOrder.isImmediate || events.last() is LimitOrderTerminated, "지정가 즉시 주문 결과에 종료 이벤트가 없습니다")

        val lastIndex = events.lastIndex
        var totalQuantity = 0L
        events.forEachIndexed { index, event ->
            val quantity =
                when (event) {
                    is TradeExecuted -> validatedLimitFillQuantity(command, limitOrder, event)
                    is OrderEnteredBook -> validatedRestingQuantity(command, limitOrder, event, index == lastIndex)
                    is LimitOrderTerminated -> validatedCancelledQuantity(command, limitOrder, event, index == lastIndex, totalQuantity)
                    else -> invalidResult("제출 결과에 취소 이벤트가 포함됐습니다")
                }
            totalQuantity = exactAdd(totalQuantity, quantity.value)
        }
        requireResult(totalQuantity == limitOrder.quantity.value, "체결 수량과 잔량의 합이 원수량과 다릅니다")
    }

    private fun validatedLimitOrder(command: SubmitOrderCommand): ValidatedLimitOrder =
        try {
            ValidatedLimitOrder.from(command)
        } catch (_: IllegalArgumentException) {
            if (command.price == null || command.quantity == null) {
                invalidResult("지정가 주문의 가격·수량이 잘못됐습니다")
            }
            if (command.quoteBudget != null) invalidResult("지정가에 시장가 예산이 포함됐습니다")
            invalidResult("GTD 지정가는 만료 여부를 확인한 뒤 GTC로 변환해야 합니다")
        }

    private fun validatedLimitFillQuantity(
        command: SubmitOrderCommand,
        limitOrder: ValidatedLimitOrder,
        trade: TradeExecuted,
    ): Quantity {
        requireResult(
            trade.takerOrderId == command.orderId && trade.takerUserId == command.userId && trade.side == command.side,
            "체결의 taker 정보가 원본 제출과 다릅니다",
        )
        requireResult(trade.makerOrderId != command.orderId && trade.quantity.value > 0, "체결 상대 또는 수량이 잘못됐습니다")
        requireResult(limitOrder.allowsExecutionPrice(trade.price), "체결가가 지정가 조건을 위반합니다")
        return trade.quantity
    }

    private fun validatedRestingQuantity(
        command: SubmitOrderCommand,
        limitOrder: ValidatedLimitOrder,
        event: OrderEnteredBook,
        isLast: Boolean,
    ): Quantity {
        requireResult(!limitOrder.isImmediate && isLast, "잔량 대기는 GTC 결과의 마지막 이벤트여야 합니다")
        requireResult(
            event.orderId == command.orderId && event.userId == command.userId && event.side == command.side &&
                event.price == limitOrder.price && event.remainingQuantity.value > 0,
            "잔량 대기 정보가 원본 제출과 다릅니다",
        )
        return event.remainingQuantity
    }

    private fun validatedCancelledQuantity(
        command: SubmitOrderCommand,
        limitOrder: ValidatedLimitOrder,
        ended: LimitOrderTerminated,
        isLast: Boolean,
        filledQuantity: Long,
    ): Quantity {
        requireResult(
            limitOrder.isImmediate && ended.timeInForce == limitOrder.timeInForce && isLast &&
                ended.orderId == command.orderId && ended.filledQuantity.value == filledQuantity,
            "지정가 즉시 주문 종료가 원본 제출·체결과 다릅니다",
        )
        requireResult(
            !limitOrder.isFillOrKill || ended.filledQuantity.isZero() || ended.cancelledQuantity.isZero(),
            "지정가 FOK는 일부만 체결할 수 없습니다",
        )
        return ended.cancelledQuantity
    }

    private fun validateMarketSubmit(
        command: SubmitOrderCommand,
        events: List<MatchingEvent>,
        marketOrder: ValidatedMarketOrder? = null,
    ) {
        try {
            val validatedOrder = marketOrder ?: ValidatedMarketOrder.from(command)
            validateMarketTradeEvents(command, validatedOrder, events)
        } catch (error: MatchingResultException) {
            throw error
        } catch (_: IllegalArgumentException) {
            invalidResult("시장가 결과의 단위 또는 정책이 잘못됐습니다")
        }
    }

    private fun validateMarketTradeEvents(
        command: SubmitOrderCommand,
        validatedOrder: ValidatedMarketOrder,
        events: List<MatchingEvent>,
    ) {
        val market = validatedOrder.market
        val ended = events.last() as? MarketOrderTerminated ?: invalidResult("시장가 결과는 종료 이벤트로 끝나야 합니다")
        requireResult(
            ended.orderId == command.orderId && ended.userId == command.userId && ended.side == command.side,
            "시장가 종료 대상이 원본 제출과 다릅니다",
        )
        ended.referencePrice?.let { reference -> market.requireOrderUnits(reference, Quantity.ZERO) }

        var totalQuantity = 0L
        var totalQuote = 0L
        var previousTrade: TradeExecuted? = null
        for (index in 0 until events.lastIndex) {
            val trade = events[index] as? TradeExecuted ?: invalidResult("시장가 결과에 체결 이외의 중간 이벤트가 있습니다")
            validateMarketTrade(command, validatedOrder, trade, ended.referencePrice, previousTrade)
            previousTrade = trade
            totalQuantity = exactAdd(totalQuantity, trade.quantity.value)
            totalQuote = exactAdd(totalQuote, market.quoteAmount(trade.price, trade.quantity).value)
        }

        val actualFee = Amount(validatedOrder.cumulativeFee(totalQuote))
        requireResult(
            ended.executedQuantity.value == totalQuantity && ended.executedQuoteAmount.value == totalQuote &&
                ended.actualFee == actualFee,
            "시장가 종료 합계가 체결 목록 또는 누적 수수료와 다릅니다",
        )
        when (validatedOrder) {
            is ValidatedMarketBuyOrder -> validateMarketBuyBudget(validatedOrder, ended)
            is ValidatedMarketSellOrder -> validateMarketSellQuantity(validatedOrder, ended)
        }
        validateMarketTerminationReason(ended)
    }

    private fun validateMarketTrade(
        command: SubmitOrderCommand,
        order: ValidatedMarketOrder,
        trade: TradeExecuted,
        reference: Price?,
        previousTrade: TradeExecuted?,
    ) {
        requireResult(
            trade.takerOrderId == command.orderId && trade.takerUserId == command.userId && trade.side == command.side &&
                trade.makerOrderId != command.orderId && trade.quantity.value > 0,
            "시장가 체결의 주문 정보 또는 수량이 잘못됐습니다",
        )
        order.market.requireOrderUnits(trade.price, trade.quantity)
        requireResult(reference != null && order.isPriceProtected(reference, trade.price), "시장가 체결이 가격 보호를 벗어났습니다")
        if (previousTrade == null) {
            requireResult(trade.price == reference, "시장가 기준은 최초 체결의 최우선 호가여야 합니다")
            return
        }
        requireResult(
            if (command.side == Side.BUY) trade.price >= previousTrade.price else trade.price <= previousTrade.price,
            "시장가 체결 가격 우선순위가 잘못됐습니다",
        )
    }

    private fun validateMarketBuyBudget(
        order: ValidatedMarketBuyOrder,
        ended: MarketOrderTerminated,
    ) {
        val unused = ended.unusedQuoteBudget
        if (ended.remainingQuantity != null || unused == null) {
            invalidResult("예산형 매수에 수량 잔량이 있거나 반환 예산이 없습니다")
        }
        val spent = exactAdd(ended.executedQuoteAmount.value, ended.actualFee.value)
        requireResult(exactAdd(spent, unused.value) == order.quoteBudget.value, "시장가 매수 예산이 보존되지 않습니다")
        requireResult(ended.reason != MarketOrderTerminationReason.QUANTITY_FILLED, "예산형 매수를 수량 전량 체결로 표시할 수 없습니다")
    }

    private fun validateMarketSellQuantity(
        order: ValidatedMarketSellOrder,
        ended: MarketOrderTerminated,
    ) {
        val remaining = ended.remainingQuantity
        if (ended.unusedQuoteBudget != null || remaining == null) {
            invalidResult("수량형 매도에 예산 잔량이 있거나 수량 잔량이 없습니다")
        }
        order.market.requireQuantityUnits(remaining)
        requireResult(exactAdd(ended.executedQuantity.value, remaining.value) == order.quantity.value, "시장가 매도 수량이 보존되지 않습니다")
        requireResult(
            (ended.reason == MarketOrderTerminationReason.QUANTITY_FILLED) == remaining.isZero() &&
                ended.reason != MarketOrderTerminationReason.BUDGET_EXHAUSTED,
            "수량형 매도의 종료 이유와 잔량이 다릅니다",
        )
    }

    private fun validateMarketTerminationReason(ended: MarketOrderTerminated) {
        val totalQuantity = ended.executedQuantity.value
        requireResult(
            ended.referencePrice != null || (totalQuantity == 0L && ended.reason == MarketOrderTerminationReason.NO_LIQUIDITY),
            "기준 호가가 없는 시장가의 종료 상태가 잘못됐습니다",
        )
        requireResult(
            totalQuantity != 0L || ended.reason != MarketOrderTerminationReason.NO_LIQUIDITY || ended.referencePrice == null,
            "빈 주문장 종료에는 기준 호가가 없어야 합니다",
        )
        requireResult(
            ended.reason != MarketOrderTerminationReason.PRICE_PROTECTION || totalQuantity > 0,
            "가격 보호로 종료하려면 기준 호가의 체결이 있어야 합니다",
        )
    }

    private fun validateCancel(
        command: CancelOrderCommand,
        events: List<MatchingEvent>,
    ) {
        requireResult(events.size == 1, "취소 결과는 이벤트 한 개여야 합니다")
        when (val event = events.single()) {
            is OrderCancelled -> {
                requireResult(
                    event.orderId == command.orderId && event.userId == command.userId && event.remainingQuantity.value > 0,
                    "취소 성공 결과가 원본 요청과 다릅니다",
                )
            }

            is OrderCancelRejected -> {
                requireResult(
                    event.orderId == command.orderId && event.userId == command.userId && event.reason.isNotBlank(),
                    "취소 거절 결과가 원본 요청과 다릅니다",
                )
            }

            else -> {
                requireResult(false, "취소 결과에 제출 이벤트가 포함됐습니다")
            }
        }
    }

    internal fun requireResult(
        valid: Boolean,
        message: String,
    ) {
        if (!valid) invalidResult(message)
    }

    private fun invalidResult(message: String): Nothing =
        throw MatchingResultException(MatchingResultException.Reason.INVALID_RESULT, message)

    internal fun exactAdd(
        left: Long,
        right: Long,
    ): Long =
        try {
            Math.addExact(left, right)
        } catch (_: ArithmeticException) {
            invalidResult("수량 또는 순번의 정수 범위를 넘었습니다")
        }
}
