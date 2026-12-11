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

data class ReservedLimitSell(
    override val limitPrice: Price,
    override val initialQuantity: Quantity,
    override val remainingQuantity: Quantity = initialQuantity,
) : ReservedOrder(OrderType.LIMIT, Side.SELL) {
    init {
        requireValidOrderQuantities(initialQuantity, remainingQuantity)
    }

    override fun matchesInitial(
        limitPrice: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): Boolean =
        limitPrice != null && this.limitPrice == limitPrice && quoteBudget == null &&
            quantity != null && initialQuantity == quantity && remainingQuantity == quantity

    override fun withRemainingQuantity(remainingQuantity: Quantity): ReservedLimitSell = copy(remainingQuantity = remainingQuantity)

    override fun validateMarketUnits(market: MarketDefinition) {
        market.requireLimitOrderUnits(limitPrice, initialQuantity, remainingQuantity)
    }

    override fun validateExecution(
        executionPrice: Price,
        liquidityRole: LiquidityRole,
    ) {
        require(side.allowsExecutionPrice(limitPrice, executionPrice)) { "SELL execution price must not be below limit price" }
    }

    override fun calculateRequirement(
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        feeReserveCalculator: TradingFeeReserveCalculator,
    ): ReservationRequirement {
        // 매도도 체결 대금이 quote 최소 단위와 Long 범위에 맞아야 한다.
        market.quoteAmount(limitPrice, initialQuantity)
        return ReservationRequirement(market.baseAssetId, Amount(initialQuantity.value))
    }
}
