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
    val maximumQuote: Long = calculateMaximumQuote(takerFeePartsPerMillion)

    /**
     * 수수료를 버림하므로 대금 x와 예산 B의 조건은 x × (D + 요율) < (B + 1) × D다.
     * D는 백만이며, B를 먼저 몫과 나머지로 나눠 Long 최대 예산에서도 곱셈이 넘치지 않게 한다.
     */
    private fun calculateMaximumQuote(feeRate: Long): Long {
        val grossRate = PARTS_PER_MILLION + feeRate
        val blocks = quoteBudget.value / grossRate
        val remainder = quoteBudget.value % grossRate
        val lastBlock = ((remainder + 1) * PARTS_PER_MILLION - 1) / grossRate
        return blocks * PARTS_PER_MILLION + lastBlock
    }

    fun affordableQuantity(
        makerPrice: Price,
        makerQuantity: Quantity,
        previousQuote: Long,
    ): Quantity {
        if (previousQuote >= maximumQuote) return Quantity.ZERO
        val quotePerStep =
            try {
                quotePerStep(makerPrice)
            } catch (_: IllegalArgumentException) {
                return Quantity.ZERO
            }
        val steps = minOf(makerQuantity.value / market.quantityStep, (maximumQuote - previousQuote) / quotePerStep)
        return Quantity(steps * market.quantityStep)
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
        val totalQuote = executedQuote + nextQuote
        return cumulativeFee(totalQuote) <= quoteBudget.value - totalQuote
    }

    fun unusedBudget(
        executedQuote: Long,
        actualFee: Long,
    ): Amount = Amount(quoteBudget.value - executedQuote - actualFee)

    private fun quotePerStep(makerPrice: Price): Long = market.quoteAmount(makerPrice, Quantity(market.quantityStep)).value

    private companion object {
        const val PARTS_PER_MILLION = 1_000_000L
    }
}
