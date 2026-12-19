package com.exchange.core.trading.protocol.capacity

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.market.MarketDefinition

/** 시작 시 메시지와 예약의 크기를 검사할 때도 실제로 접수할 수 있는 주문을 사용한다. */
internal class OrderSizeProbe(
    market: MarketDefinition,
) {
    val price: Price = market.admissibleLimitPrice()
    val quantity: Quantity
    val budget = Amount(market.rules.minimumAmount ?: 1L)

    init {
        val entry = Quantity(market.entryStep)
        quantity =
            if (market.rules.isFixed) {
                entry
            } else {
                val perStep = market.quoteAmount(price, entry)
                val steps = Math.ceilDiv(budget.value, perStep.value)
                Quantity(Math.multiplyExact(steps, entry.value))
            }
        market.requireInitialLimit(price, quantity)
    }
}
