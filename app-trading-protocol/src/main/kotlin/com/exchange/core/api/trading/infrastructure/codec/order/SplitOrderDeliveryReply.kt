package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.trading.policy.PolicyReply
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole

data class SplitOrderDeliveryReply(
    val correlationId: Long,
    val code: String,
    val role: TradingServiceRole,
    val lineage: ClusterLineage,
    val topologySha256: String,
    val appliedLogPosition: Long,
    val ack: FundsMatchingAppliedAck? = null,
    val expectedSequence: Long? = null,
    val control: BoundedTradingReply? = null,
    val lifecycle: String? = null,
    val cancellation: CancelReceipt? = null,
    val settlementProgress: AdmissionSettlementProgress? = null,
    val preparedActivationSha256: String? = null,
    val policy: PolicyReply? = null,
)
