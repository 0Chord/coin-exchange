package com.exchange.core.matching.command

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

/** 체결 대금과 누적 수수료를 합쳐 예산 안에서 매수할 수 있는 수량을 구한다. */
internal class ValidatedMarketBuyOrder(
    market: MarketDefinition,
    val quoteBudget: Amount,
    protectionBasisPoints: Int,
    takerFeePartsPerMillion: Long,
) : ValidatedMarketOrder(market, Side.BUY, protectionBasisPoints, takerFeePartsPerMillion) {
    /** 수량 step의 개수를 이진 탐색한다. */
    fun affordableQuantity(
        makerPrice: Price,
        makerQuantity: Quantity,
        previousQuote: Long,
    ): Quantity {
        val budget = quoteBudget.value
        val quotePerStep =
            try {
                quotePerStep(makerPrice)
            } catch (_: IllegalArgumentException) {
                return Quantity.ZERO
            }
        var lowerSteps = 0L
        var upperSteps = minOf(makerQuantity.value / market.quantityStep, (budget - previousQuote) / quotePerStep)
        while (lowerSteps < upperSteps) {
            val distance = upperSteps - lowerSteps
            val candidateSteps = lowerSteps + distance / 2 + distance % 2
            val candidateQuote = previousQuote + candidateSteps * quotePerStep
            if (cumulativeFee(candidateQuote) <= budget - candidateQuote) {
                lowerSteps = candidateSteps
            } else {
                upperSteps = candidateSteps - 1
            }
        }
        return Quantity(lowerSteps * market.quantityStep)
    }

    fun canAffordAdditionalStep(
        makerPrice: Price,
        executedQuote: Long,
    ): Boolean {
        val nextQuote =
            try {
                quotePerStep(makerPrice)
            } catch (_: IllegalArgumentException) {
                return false
            }
        val budget = quoteBudget.value
        if (nextQuote > budget - executedQuote) return false
        val candidateQuote = executedQuote + nextQuote
        return cumulativeFee(candidateQuote) <= budget - candidateQuote
    }

    fun unusedBudget(
        executedQuote: Long,
        actualFee: Long,
    ): Amount = Amount(quoteBudget.value - executedQuote - actualFee)

    private fun quotePerStep(makerPrice: Price): Long = market.quoteAmount(makerPrice, Quantity(market.quantityStep)).value
}
