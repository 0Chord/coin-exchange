package com.exchange.core.trading.protocol.capacity

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.market.MarketDefinition

/** 시작 시 메시지와 예약의 크기를 검사할 때도 실제로 접수할 수 있는 주문을 사용한다. */
internal class OrderSizeProbe(
    market: MarketDefinition,
) {
    val price: Price
    val quantity: Quantity
    val budget = market.orderPolicy?.minimumAmount ?: Amount(1)

    init {
        if (market.orderPolicy == null) {
            price = Price(market.priceTick)
            quantity = Quantity(market.quantityStep)
        } else {
            val band =
                requireNotNull(
                    market.priceBands().firstOrNull {
                        stepsFor(market, Price(it.fromInclusive)) <= Long.MAX_VALUE / market.quantityStep
                    },
                ) { "minimum order quantity exceeds capacity" }
            price = Price(band.fromInclusive)
            quantity = Quantity(stepsFor(market, price) * market.quantityStep)
            market.requireInitialLimit(price, quantity)
        }
    }

    private fun stepsFor(
        market: MarketDefinition,
        price: Price,
    ): Long {
        val perStep = market.quoteAmount(price, Quantity(market.quantityStep))
        return 1 + (budget.value - 1) / perStep.value
    }
}
