package com.exchange.core.trading.protocol.result

data class MatchingResultAck(
    val status: MatchingResultAckStatus,
    val fundsSettledThrough: Long,
)
