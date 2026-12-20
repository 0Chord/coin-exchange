package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

internal data class OrderDeliveryFrame(
    val correlation: Long,
    val bytes: ByteArray,
    val createdAt: Long,
    var accepted: Boolean = false,
)
