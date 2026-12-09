package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.market.MarketDefinition

class BuyOrderFundingQuoteCalculator(
    private val feeReserveCalculator: TradingFeeReserveCalculator,
) {
    /** 체결 역할이 정해지기 전이므로 maker·taker 중 높은 요율의 수수료를 대금에 더한다. */
    fun calculate(
        market: MarketDefinition,
        tradeBudgetAmount: Amount,
        feePolicySnapshot: TradingFeePolicySnapshot,
    ): BuyOrderFundingQuote {
        require(tradeBudgetAmount.value > 0) {
            "BUY trade budget must be positive"
        }

        require(
            feePolicySnapshot.productType == FeeProductType.SPOT,
        ) {
            "BUY order funding requires a SPOT fee policy"
        }

        val feeReserveRate =
            feePolicySnapshot.maximumRate()

        val feeReserveAmount =
            feeReserveCalculator.calculateReserve(
                feeReserveBaseAmount = tradeBudgetAmount,
                maximumFeeRate = feeReserveRate,
            )

        val totalRequiredAmount =
            calculateTotalRequiredAmount(
                tradeBudgetAmount = tradeBudgetAmount,
                feeReserveAmount = feeReserveAmount,
            )

        return BuyOrderFundingQuote(
            quoteAssetId = market.quoteAssetId,
            tradeBudgetAmount = tradeBudgetAmount,
            feeReserveAmount = feeReserveAmount,
            totalRequiredAmount = totalRequiredAmount,
            feeReserveRate = feeReserveRate,
        )
    }

    private fun calculateTotalRequiredAmount(
        tradeBudgetAmount: Amount,
        feeReserveAmount: Amount,
    ): Amount {
        val totalRequiredValue =
            try {
                Math.addExact(
                    tradeBudgetAmount.value,
                    feeReserveAmount.value,
                )
            } catch (error: ArithmeticException) {
                throw IllegalArgumentException(
                    "BUY total required amount overflow",
                    error,
                )
            }

        return Amount(totalRequiredValue)
    }
}
