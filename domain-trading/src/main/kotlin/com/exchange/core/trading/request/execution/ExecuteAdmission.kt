package com.exchange.core.trading.request.execution

import com.exchange.core.common.MarketId
import com.exchange.core.trading.request.topology.ClusterLineage

data class ExecuteAdmission(
    val lineage: ClusterLineage,
    val marketId: MarketId,
    val marketAdmissionSequence: Long,
    val admissionSequence: Long,
)
