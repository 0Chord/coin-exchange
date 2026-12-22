package com.exchange.core.matching.result

import com.exchange.core.common.Quantity
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedLimitOrder
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.TimeInForce

internal object LimitOrderResultValidator {
    fun validate(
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
            if (command.timeInForce == TimeInForce.GTD) invalidResult("GTD 지정가는 만료 여부를 확인한 뒤 GTC로 변환해야 합니다")
            invalidResult("지정가 주문의 마켓, 호가 단위 또는 주문 금액이 잘못됐습니다")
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
        try {
            command.marketDefinition?.requireExecutionUnits(trade.price, trade.quantity)
        } catch (_: IllegalArgumentException) {
            invalidResult("지정가 체결의 가격이나 수량 단위가 잘못됐습니다")
        }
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
}
