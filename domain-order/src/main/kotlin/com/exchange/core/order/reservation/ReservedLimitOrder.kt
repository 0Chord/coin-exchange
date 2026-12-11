package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

sealed class ReservedLimitOrder(
    side: Side,
    validatedInitialQuantity: Quantity,
    validatedRemainingQuantity: Quantity,
) : ReservedQuantityOrder(
        orderType = OrderType.LIMIT,
        side = side,
        validatedInitialQuantity = validatedInitialQuantity,
        validatedRemainingQuantity = validatedRemainingQuantity,
    ) {
    abstract override val limitPrice: Price

    override fun matchesInitial(
        limitPrice: Price?,
        quantity: Quantity?,
        quoteBudget: Amount?,
    ): Boolean =
        limitPrice != null && this.limitPrice == limitPrice && quoteBudget == null &&
            quantity != null && initialQuantity == quantity && remainingQuantity == quantity

    override fun validateMarketUnits(market: MarketDefinition) {
        market.requireOrderUnits(limitPrice, initialQuantity)
        if (remainingQuantity != initialQuantity) {
            market.requireQuantityUnits(remainingQuantity)
        }
    }
}
