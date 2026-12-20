package com.exchange.core.api.trading.infrastructure.aeron.gateway.access

/** HTTP 경계의 송수신은 선택한 wire와 무관하게 연결 소유 스레드 하나가 담당한다. */
interface BoundedGatewayTransport : AutoCloseable {
    val leadershipTermId: Long? get() = null

    fun offer(bytes: ByteArray): Long

    fun poll(): Int
}
