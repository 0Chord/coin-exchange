package com.exchange.core.api.trading.infrastructure.aeron.transport

import io.aeron.cluster.client.AeronCluster

interface SplitOrderDeliveryConnection : AutoCloseable {
    val isClosed: Boolean

    /** 실제 Aeron 연결일 때만 현재 전송 핸들을 조회한다. */
    val aeronCluster: AeronCluster? get() = null

    fun offer(bytes: ByteArray): Long

    fun poll(): Int

    fun keepAlive(): Boolean
}
