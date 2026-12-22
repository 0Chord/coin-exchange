package com.exchange.core.trading.policy

import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce

data class PolicyLimit(
    val orderType: OrderType,
    val side: Side,
    val minimumAmount: Long?,
    val maximumAmount: Long?,
    val allowed: Set<TimeInForce>,
)
