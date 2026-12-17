package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side

data class ReservedMarketBuy(
    override val quoteBudget: Amount,
) : ReservedOrder(OrderType.MARKET, Side.BUY) {
    init {
        require(quoteBudget.value > 0) { "market BUY must reserve its complete quote budget" }
    }

    override fun matchesInitial(
        limitPrice: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): Boolean = limitPrice == null && quantity == null && quoteBudget != null && this.quoteBudget == quoteBudget

    override fun validateMarketUnits(market: MarketDefinition) = market.requireInitialBudget(quoteBudget)

    override fun validateExecution(
        executionPrice: Price,
        liquidityRole: LiquidityRole,
    ) {
        require(liquidityRole == LiquidityRole.TAKER) { "market orders cannot be makers" }
    }

    override fun calculateRequirement(
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        feeReserveCalculator: TradingFeeReserveCalculator,
    ): ReservationRequirement = ReservationRequirement(market.quoteAssetId, quoteBudget)
}
