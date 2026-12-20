package com.exchange.core.api.trading.infrastructure.codec.bounded

import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.topology.ClusterLineage

data class BoundedTradingReply(
    val correlationId: Long,
    val code: String,
    val appliedLogPosition: Long,
    val admission: AdmissionReceipt? = null,
    val epoch: Long? = null,
    val retiredThrough: Long? = null,
    val markets: List<BoundedMarketProgress> = emptyList(),
    val lifecycle: String? = null,
    val lastAdmissionSequence: Long? = null,
    val funding: com.exchange.core.ledger.opening.OpeningBalanceResult? = null,
    val lineage: ClusterLineage? = null,
)
