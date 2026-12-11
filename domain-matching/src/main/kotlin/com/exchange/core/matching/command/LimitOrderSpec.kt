package com.exchange.core.matching.command

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce

internal class LimitOrderSpec private constructor(
    val price: Price,
    val quantity: Quantity,
    private val side: Side,
    val timeInForce: TimeInForce,
) {
    val isImmediate: Boolean get() = timeInForce != TimeInForce.GTC
    val isFillOrKill: Boolean get() = timeInForce == TimeInForce.FOK

    fun allowsExecutionPrice(makerPrice: Price): Boolean = side.allowsExecutionPrice(price, makerPrice)

    companion object {
        inline fun from(
            command: SubmitOrderCommand,
            onMissingPriceOrQuantity: () -> Nothing = { throw IllegalArgumentException("LIMIT requires price and quantity") },
            onUnexpectedBudget: () -> Nothing = { throw IllegalArgumentException("LIMIT cannot carry a market budget") },
        ): LimitOrderSpec {
            val price = command.price
            val quantity = command.quantity
            if (price == null || quantity == null) onMissingPriceOrQuantity()
            if (command.quoteBudget != null) onUnexpectedBudget()
            return LimitOrderSpec(price, quantity, command.side, command.timeInForce)
        }
    }
}
