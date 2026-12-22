package com.exchange.core.trading.protocol

import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope

data class MatchingIntakeReply(
    val status: MatchingIntakeStatus,
    val result: MatchingResultEnvelope? = null,
    val ack: FundsMatchingAppliedAck? = null,
    val expectedSequence: Long? = null,
    val expirations: List<MatchingResultEnvelope> = emptyList(),
)
