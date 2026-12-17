package com.exchange.core.matching.command

import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.Side

/** [ValidatedMarketOrder.from]에서 마켓의 거래 수량 간격을 검증한 매도 원수량을 담는다. */
internal class ValidatedMarketSellOrder(
    market: MarketDefinition,
    val quantity: Quantity,
    protectionBasisPoints: Int,
    takerFeePartsPerMillion: Long,
) : ValidatedMarketOrder(market, Side.SELL, protectionBasisPoints, takerFeePartsPerMillion) {
    fun acceptsReferencePrice(price: Price): Boolean = market.acceptsOrderAmount(price, quantity)
}
