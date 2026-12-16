package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingServiceRole

data class OrderQuerySourceReply(
    val correlationId: Long,
    val code: String,
    val role: TradingServiceRole? = null,
    val lineage: ClusterLineage? = null,
    val topologySha256: String = "",
    val consumerId: String = "",
    val streams: Map<String, MatchingResultStream> = emptyMap(),
    val contexts: Map<String, TradingMarketContext> = emptyMap(),
    val progress: List<OrderQuerySourceProgress> = emptyList(),
    val admission: FundsOrderDispatch? = null,
    val result: MatchingResultEnvelope? = null,
    val inputContractVersion: Int = 2,
    val settlement: SettlementFact? = null,
    val capabilityVersion: Int = 1,
    val ledgerProgress: FundsLedgerProgress? = null,
    val ledgerBatch: FundsLedgerBatch? = null,
    val recovery: OrderQueryRecovery? = null,
)
