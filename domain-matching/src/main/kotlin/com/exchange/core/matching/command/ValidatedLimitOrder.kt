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
        fun from(command: SubmitOrderCommand): ValidatedLimitOrder {
            val price = command.price
            val quantity = command.quantity
            require(price != null && quantity != null) { "LIMIT requires price and quantity" }
            require(command.quoteBudget == null) { "LIMIT cannot carry a market budget" }
            require(command.timeInForce != TimeInForce.GTD) { "GTD requires an expiration check and conversion to GTC before matching" }
            command.marketDefinition?.let { market ->
                require(market.marketId == command.marketId) { "market definition does not match the command" }
                market.requireInitialLimit(price, quantity)
            }
            return ValidatedLimitOrder(price, quantity, command.side, command.timeInForce)
        }
    }
}
