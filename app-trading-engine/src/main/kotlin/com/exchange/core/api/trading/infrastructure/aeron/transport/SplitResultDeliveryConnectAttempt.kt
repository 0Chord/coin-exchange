package com.exchange.core.api.trading.infrastructure.aeron.transport

interface SplitResultDeliveryConnectAttempt : AutoCloseable {
    fun poll(): SplitResultDeliveryConnection?
}
