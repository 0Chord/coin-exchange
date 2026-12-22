package com.exchange.core.api.trading.infrastructure.aeron.settings

import com.exchange.core.trading.request.topology.ClusterLineage

/** 업무 담당의 lineage와 실제 전송 위치를 분리한다. 연결 정보는 실행 identity에 결속한다. */
internal data class SplitMatchingTarget(
    val lineage: ClusterLineage,
    val clusterId: Int,
    val ingressEndpoints: String,
)
