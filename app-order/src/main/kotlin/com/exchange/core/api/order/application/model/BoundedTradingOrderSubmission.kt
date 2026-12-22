package com.exchange.core.api.order.application.model

import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce

/** 공개 애플리케이션 입력이다. 전송 adapter가 wire 명령을 구성한다. */
data class BoundedTradingOrderSubmission(
    val userId: String,
    val channel: Int,
    val epoch: Long,
    val sequence: Long,
    val expectedConfigurationVersion: Long,
    val marketId: String,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val price: Long? = null,
    val quantity: Long? = null,
    val quoteBudget: Long? = null,
    val expiresAtEpochMillis: Long? = null,
    val expectedMarketRevision: Long? = null,
    val expectedMemberRevision: Long? = null,
)
