package com.exchange.core.api.trading.infrastructure.aeron.transport

import io.aeron.cluster.client.AeronCluster

interface SplitOrderDeliveryConnectAttempt : AutoCloseable {
    /** 첫 poll 전 연결 설정을 확인할 수 있는 실제 Aeron context다. */
    val aeronContext: AeronCluster.Context? get() = null

    fun poll(): SplitOrderDeliveryConnection?
}
