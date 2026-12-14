package com.exchange.core.trading.request.topology

/** 리더/프로세스 재시작에서도 유지하는 128-bit 업무 이력 식별자. 여기서 난수를 만들지 않는다. */
data class ClusterLineage(
    val high: Long,
    val low: Long,
)
