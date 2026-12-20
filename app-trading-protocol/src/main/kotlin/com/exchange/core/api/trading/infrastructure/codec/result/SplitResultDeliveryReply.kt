package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole

data class SplitResultDeliveryReply(
    val correlationId: Long,
    val code: String,
    val role: TradingServiceRole,
    val lineage: ClusterLineage,
    val topologySha256: String,
    val appliedLogPosition: Long,
    val ack: MatchingFundsSettledAck? = null,
    val expectedSequence: Long? = null,
    val resultIssued: Long? = null,
    val lifecycle: TradingLifecycle? = null,
)
