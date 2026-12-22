package com.exchange.core.matching.processor

/**
 * 마켓별 관측값. 대기 건수는 실행 중인 명령을 제외하고, 상한을 설정하지 않으면 [queueCapacity]는 null이다.
 * 성공, 처리 중 실패, 실행 전 거절을 따로 센다. 각 값은 조회 중에도 바뀔 수 있다.
 */
data class MarketWorkerMetrics(
    val status: MarketWorkerStatus,
    val queueDepth: Int,
    val queueCapacity: Int?,
    val completedCount: Long,
    val failedCount: Long,
    val rejectedCount: Long,
)
