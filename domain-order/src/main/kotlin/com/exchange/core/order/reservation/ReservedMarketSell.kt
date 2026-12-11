package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

data class ReservedMarketSell(
    override val initialQuantity: Quantity,
    override val remainingQuantity: Quantity = initialQuantity,
) : ReservedQuantityOrder(OrderType.MARKET, Side.SELL, initialQuantity, remainingQuantity) {
    override fun matchesInitial(
        limitPrice: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): Boolean =
        limitPrice == null && quoteBudget == null &&
            quantity != null && initialQuantity == quantity && remainingQuantity == quantity

    override fun withRemainingQuantity(remainingQuantity: Quantity): ReservedMarketSell = copy(remainingQuantity = remainingQuantity)

    override fun validateMarketUnits(market: MarketDefinition) {
        market.requireQuantityUnits(initialQuantity)
        if (remainingQuantity != initialQuantity) {
            market.requireQuantityUnits(remainingQuantity)
        }
    }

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
    ): ReservationRequirement = ReservationRequirement(market.baseAssetId, Amount(initialQuantity.value))
}
