package com.exchange.core.api.trading.infrastructure.aeron.gateway

/** 같은 Gateway JVM의 시각과 고정 구간만 전달한다. 식별자는 metric tag로 쓰지 않는다. */
data class GatewayRequestTiming(
    val userId: String,
    val requestId: String,
    val orderId: String,
    val enqueuedNs: Long,
    val resultReadyNs: Long,
    val completedNs: Long,
    val phaseDurationsNs: Map<String, Long>,
    val admissionSequence: Long? = null,
)
