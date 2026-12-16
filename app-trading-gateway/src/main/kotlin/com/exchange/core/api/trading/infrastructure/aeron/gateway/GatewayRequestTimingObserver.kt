package com.exchange.core.api.trading.infrastructure.aeron.gateway

fun interface GatewayRequestTimingObserver {
    fun onRequestCompleted(timing: GatewayRequestTiming)
}
