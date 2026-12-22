package com.exchange.core.api.trading.api.query

import com.exchange.core.api.trading.application.model.order.OrderQueryFinancialStatus
import com.exchange.core.api.trading.application.model.order.OrderQueryOrderState
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.fasterxml.jackson.annotation.JsonInclude
import java.time.Instant

internal data class OrderListItemResponse(
    val orderId: String,
    val marketId: String,
    val side: Side,
    val price: Long?,
    val state: OrderQueryOrderState,
    val financialStatus: OrderQueryFinancialStatus,
    val initialQuantity: Long?,
    val filledQuantity: Long,
    val remainingQuantity: Long?,
    val cancelledQuantity: Long,
    val notExecutedQuantity: Long,
    val admissionSequence: Long,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val quoteBudget: Long?,
    val executedQuoteAmount: Long?,
    val actualFee: Long?,
    val unusedQuoteBudget: Long?,
    val releasedAmount: Long?,
    val terminationReason: String?,
    val referencePrice: Long?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val expiresAt: Instant? = null,
)
