package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

class OrderReservationCalculator(
    private val buyOrderFundingQuoteCalculator: BuyOrderFundingQuoteCalculator,
) {
    /**
     * 지정가 매수는 대금과 수수료, 시장가 매수는 수수료를 포함한 [quoteBudget], 매도는 판매 수량을 예약한다.
     * 지정가 주문의 대금은 quote 자산의 최소 단위와 Long 범위에 맞아야 한다.
     */
    fun calculate(
        market: MarketDefinition,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        feePolicySnapshot: TradingFeePolicySnapshot,
        orderType: OrderType = OrderType.LIMIT,
        quoteBudget: Amount? = null,
    ): ReservationRequirement {
        if (orderType == OrderType.MARKET) return calculateMarket(market, side, price, quantity, quoteBudget)
        require(quoteBudget == null) { "LIMIT orders cannot carry a quote budget" }
        val limitPrice = requireNotNull(price) { "LIMIT price is required" }
        val requestedQuantity = requireNotNull(quantity) { "LIMIT quantity is required" }
        return calculateLimit(market, side, limitPrice, requestedQuantity, feePolicySnapshot)
    }

    private fun calculateLimit(
        market: MarketDefinition,
        side: Side,
        limitPrice: Price,
        requestedQuantity: Quantity,
        feePolicySnapshot: TradingFeePolicySnapshot,
    ): ReservationRequirement {
        require(requestedQuantity.value > 0) {
            "reservation quantity must be positive"
        }
        market.requireOrderUnits(limitPrice, requestedQuantity)

        // 매도는 수량을 예약하지만 정산할 대금도 미리 검증해야 한다.
        val quoteAmount = market.quoteAmount(limitPrice, requestedQuantity)

        return when (side) {
            Side.BUY -> {
                val fundingQuote =
                    buyOrderFundingQuoteCalculator.calculate(
                        market = market,
                        tradeBudgetAmount = quoteAmount,
                        feePolicySnapshot = feePolicySnapshot,
                    )

                ReservationRequirement(
                    assetId = fundingQuote.quoteAssetId,
                    tradeReserveAmount = fundingQuote.tradeBudgetAmount,
                    feeReserveAmount = fundingQuote.feeReserveAmount,
                )
            }

            Side.SELL -> {
                ReservationRequirement(
                    assetId = market.baseAssetId,
                    tradeReserveAmount = Amount(requestedQuantity.value),
                    feeReserveAmount = Amount.ZERO,
                )
            }
        }
    }

    private fun calculateMarket(
        market: MarketDefinition,
        side: Side,
        price: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): ReservationRequirement {
        require(market.marketOrderProtectionBps != null) { "market orders require configured price protection" }
        require(price == null) { "market orders cannot carry a limit price" }
        return when (side) {
            Side.BUY -> {
                require(quantity == null) { "market BUY cannot carry a requested quantity" }
                val budget = requireNotNull(quoteBudget) { "market BUY quote budget is required" }
                require(budget.value > 0) { "market BUY quote budget must be positive" }
                ReservationRequirement(market.quoteAssetId, budget, Amount.ZERO)
            }

            Side.SELL -> {
                require(quoteBudget == null) { "market SELL cannot carry a quote budget" }
                val requestedQuantity = requireNotNull(quantity) { "market SELL quantity is required" }
                require(requestedQuantity.value > 0) { "market SELL quantity must be positive" }
                market.requireQuantityUnits(requestedQuantity)
                ReservationRequirement(market.baseAssetId, Amount(requestedQuantity.value), Amount.ZERO)
            }
        }
    }
}
