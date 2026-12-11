package com.exchange.core.matching.command

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce

/** 지정가의 가격·수량을 확인하고 체결가 허용 범위와 GTC·IOC·FOK 잔량 처리 조건을 판단한다. */
internal class ValidatedLimitOrder private constructor(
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
        ): ValidatedLimitOrder {
            val price = command.price
            val quantity = command.quantity
            if (price == null || quantity == null) onMissingPriceOrQuantity()
            if (command.quoteBudget != null) onUnexpectedBudget()
            return ValidatedLimitOrder(price, quantity, command.side, command.timeInForce)
        }
    }
}
