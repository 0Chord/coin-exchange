package com.exchange.core.matching.command

import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition

internal class MarketSellSpec(
    market: MarketDefinition,
    val quantity: Quantity,
    protectionBasisPoints: Int,
    takerFeePartsPerMillion: Long,
) : MarketOrderSpec(market, Side.SELL, protectionBasisPoints, takerFeePartsPerMillion)
