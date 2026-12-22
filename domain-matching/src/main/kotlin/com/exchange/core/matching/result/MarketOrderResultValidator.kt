package com.exchange.core.matching.result

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedMarketBuyOrder
import com.exchange.core.matching.command.ValidatedMarketOrder
import com.exchange.core.matching.command.ValidatedMarketSellOrder
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.Side

internal object MarketOrderResultValidator {
    fun validate(
        command: SubmitOrderCommand,
        events: List<MatchingEvent>,
        marketOrder: ValidatedMarketOrder? = null,
    ) {
        try {
            val validatedOrder = marketOrder ?: ValidatedMarketOrder.from(command)
            validateTrades(command, validatedOrder, events)
        } catch (error: MatchingResultException) {
            throw error
        } catch (_: IllegalArgumentException) {
            invalidResult("시장가 결과의 단위 또는 정책이 잘못됐습니다")
        }
    }

    private fun validateTrades(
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
        ended.referencePrice?.let { reference -> market.requireExecutionUnits(reference, Quantity.ZERO) }
        validateInitialAmount(validatedOrder, ended, events.size)

        var totalQuantity = 0L
        var totalQuote = 0L
        var previousTrade: TradeExecuted? = null
        for (index in 0 until events.lastIndex) {
            val trade = events[index] as? TradeExecuted ?: invalidResult("시장가 결과에 체결 이외의 중간 이벤트가 있습니다")
            validateTrade(command, validatedOrder, trade, ended.referencePrice, previousTrade)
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
            is ValidatedMarketBuyOrder -> validateBuyBudget(validatedOrder, ended)
            is ValidatedMarketSellOrder -> validateSellQuantity(validatedOrder, ended)
        }
        validateTerminationReason(ended)
    }

    private fun validateInitialAmount(
        order: ValidatedMarketOrder,
        ended: MarketOrderTerminated,
        eventCount: Int,
    ) {
        val reference = ended.referencePrice
        val outsideLimits = order is ValidatedMarketSellOrder && reference != null && !order.acceptsReferencePrice(reference)
        requireResult(
            (ended.reason == MarketOrderTerminationReason.ORDER_AMOUNT_OUT_OF_RANGE) == outsideLimits,
            "시장가 주문의 기준가와 금액 한도 판정이 다릅니다",
        )
        requireResult(!outsideLimits || eventCount == 1, "주문 금액 한도를 벗어난 시장가 매도에 체결이 있습니다")
    }

    private fun validateTrade(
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
        order.market.requireExecutionUnits(trade.price, trade.quantity)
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

    private fun validateBuyBudget(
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

    private fun validateSellQuantity(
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

    private fun validateTerminationReason(ended: MarketOrderTerminated) {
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
}
