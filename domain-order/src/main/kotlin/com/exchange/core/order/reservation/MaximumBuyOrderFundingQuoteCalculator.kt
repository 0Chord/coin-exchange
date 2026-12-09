package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.market.MarketDefinition
import java.math.BigInteger

/** 수수료 예약액을 포함해 가용 잔고 안에서 낼 수 있는 최대 매수 대금을 구한다. */
class MaximumBuyOrderFundingQuoteCalculator(
    private val fundingQuoteCalculator: BuyOrderFundingQuoteCalculator,
) {
    fun calculate(
        market: MarketDefinition,
        availableQuoteAmount: Amount,
        feePolicySnapshot: TradingFeePolicySnapshot,
    ): BuyOrderFundingQuote {
        require(availableQuoteAmount.value > 0) {
            "available quote amount must be positive"
        }

        val maximumFeeRate = feePolicySnapshot.maximumRate()

        val maximumTradeBudgetAmount =
            calculateMaximumTradeBudget(
                availableQuoteAmount = availableQuoteAmount,
                maximumFeeRate = maximumFeeRate,
            )

        require(maximumTradeBudgetAmount.value > 0) {
            "available quote amount must fund a positive BUY trade budget"
        }

        return fundingQuoteCalculator.calculate(
            market = market,
            tradeBudgetAmount = maximumTradeBudgetAmount,
            feePolicySnapshot = feePolicySnapshot,
        )
    }

    private fun calculateMaximumTradeBudget(
        availableQuoteAmount: Amount,
        maximumFeeRate: FeeRate,
    ): Amount {
        val numerator =
            BigInteger
                .valueOf(availableQuoteAmount.value)
                .multiply(
                    BigInteger.valueOf(FeeRate.DENOMINATOR),
                )

        val denominator =
            BigInteger.valueOf(
                FeeRate.DENOMINATOR +
                    maximumFeeRate.partsPerMillion,
            )

        // 대금을 버림해야 수수료를 올림해도 총액이 가용 잔고를 넘지 않는다.
        val maximumTradeBudget =
            numerator.divide(denominator)

        return Amount(
            maximumTradeBudget.longValueExact(),
        )
    }
}
