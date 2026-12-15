package com.exchange.core.trading.protocol.dispatch

data class FundsDispatchAck(
    val status: FundsDispatchAckStatus,
    val matchingAppliedThrough: Long,
)
