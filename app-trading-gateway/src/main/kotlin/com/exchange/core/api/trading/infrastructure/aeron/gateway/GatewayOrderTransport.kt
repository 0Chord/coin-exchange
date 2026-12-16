package com.exchange.core.api.trading.infrastructure.aeron.gateway

import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload

/** 송수신과 대기 요청 관리를 나눈다. 모든 메서드는 gateway의 연결 소유 스레드가 호출한다. */
interface GatewayOrderTransport : AutoCloseable {
    fun offer(bytes: ByteArray): Long

    fun poll(receive: (AdmissionResultPayload) -> Unit): Int
}
