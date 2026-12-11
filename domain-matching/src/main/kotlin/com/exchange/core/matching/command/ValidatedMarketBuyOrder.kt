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
                // 한 step의 대금이 Long 범위를 넘으면 현재 예산으로 살 수 없다.
                return Quantity.ZERO
            }
        var lowerSteps = 0L
        var upperSteps = minOf(makerQuantity.value / market.quantityStep, (budget - previousQuote) / quotePerStep)
        while (lowerSteps < upperSteps) {
            val distance = upperSteps - lowerSteps
            val candidateSteps = lowerSteps + distance / 2 + distance % 2
            // 탐색 상한 때문에 수수료를 제외한 누적 대금은 예산과 Long 범위 안에 있다.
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
