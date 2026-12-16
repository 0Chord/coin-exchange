package com.exchange.core.api.trading.infrastructure.aeron.transport

interface SplitResultDeliveryConnection : AutoCloseable {
    val isClosed: Boolean

    fun offer(bytes: ByteArray): Long

    fun poll(): Int

    fun keepAlive(): Boolean
}
