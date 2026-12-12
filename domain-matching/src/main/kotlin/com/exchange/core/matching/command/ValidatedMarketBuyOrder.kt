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
    /** 대금 기준 최대 수량이 수수료까지 포함해 예산을 넘을 때만 이진 탐색한다. */
    fun affordableQuantity(
        makerPrice: Price,
        makerQuantity: Quantity,
        previousQuote: Long,
    ): Quantity {
        val quotePerStep =
            try {
                quotePerStep(makerPrice)
            } catch (_: IllegalArgumentException) {
                return Quantity.ZERO
            }
        val maxSteps = minOf(makerQuantity.value / market.quantityStep, (quoteBudget.value - previousQuote) / quotePerStep)
        if (maxSteps <= 0) return Quantity.ZERO
        if (canAfford(previousQuote + maxSteps * quotePerStep)) return Quantity(maxSteps * market.quantityStep)
        return searchAffordableQuantity(previousQuote, quotePerStep, maxSteps - 1)
    }

    private fun searchAffordableQuantity(
        previousQuote: Long,
        quotePerStep: Long,
        maxSteps: Long,
    ): Quantity {
        var lowerSteps = 0L
        var upperSteps = maxSteps
        while (lowerSteps < upperSteps) {
            val distance = upperSteps - lowerSteps
            val candidateSteps = lowerSteps + distance / 2 + distance % 2
            if (canAfford(previousQuote + candidateSteps * quotePerStep)) {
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
        if (nextQuote > quoteBudget.value - executedQuote) return false
        return canAfford(executedQuote + nextQuote)
    }

    fun unusedBudget(
        executedQuote: Long,
        actualFee: Long,
    ): Amount = Amount(quoteBudget.value - executedQuote - actualFee)

    private fun canAfford(totalQuote: Long): Boolean = cumulativeFee(totalQuote) <= quoteBudget.value - totalQuote

    private fun quotePerStep(makerPrice: Price): Long = market.quoteAmount(makerPrice, Quantity(market.quantityStep)).value
}
