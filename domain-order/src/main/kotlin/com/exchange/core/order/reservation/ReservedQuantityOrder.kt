package com.exchange.core.order.reservation

import com.exchange.core.common.Quantity
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side

sealed class ReservedQuantityOrder(
    orderType: OrderType,
    side: Side,
    validatedInitialQuantity: Quantity,
    validatedRemainingQuantity: Quantity,
) : ReservedOrder(orderType, side) {
    abstract override val initialQuantity: Quantity
    abstract override val remainingQuantity: Quantity

    init {
        require(validatedInitialQuantity.value > 0) { "initialQuantity must be positive" }
        require(validatedRemainingQuantity <= validatedInitialQuantity) {
            "remaining quantity must not exceed initial quantity"
        }
    }

    abstract fun withRemainingQuantity(remainingQuantity: Quantity): ReservedQuantityOrder
}
