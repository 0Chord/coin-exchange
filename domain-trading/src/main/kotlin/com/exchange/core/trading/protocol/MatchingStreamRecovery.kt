package com.exchange.core.trading.protocol

import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

class MatchingStreamRecovery(
    val stream: FundsDispatchStream,
    val appliedThrough: Long,
    val lastSourceAdmissionSequence: Long,
    val resultIssued: Long,
    val fundsSettledThrough: Long,
    val settledEngineSequence: Long,
    outstanding: List<MatchingResultEnvelope>,
    val resultBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
    val lastSourceMarketAdmissionSequence: Long = appliedThrough,
    val settledDispatchThrough: Long = fundsSettledThrough,
) {
    val outstanding: List<MatchingResultEnvelope> = java.util.List.copyOf(outstanding)
}
