package com.exchange.core.api.marketdata.application.model

import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.fasterxml.jackson.annotation.JsonInclude

data class PublicOrderLimit(
    val orderType: String,
    val side: String,
    val allowed: List<String>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val minimumAmount: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val maximumAmount: String? = null,
) {
    init {
        Side.valueOf(side)
        require(allowed.isNotEmpty() && allowed == allowed.distinct().sorted())
        allowed.forEach(TimeInForce::valueOf)
        if (OrderType.valueOf(orderType) == OrderType.MARKET) require(allowed == listOf("IOC"))
        require((minimumAmount == null) == (maximumAmount == null))
        minimumAmount?.let(::requirePositiveInteger)
        maximumAmount?.let(::requirePositiveInteger)
    }
}
