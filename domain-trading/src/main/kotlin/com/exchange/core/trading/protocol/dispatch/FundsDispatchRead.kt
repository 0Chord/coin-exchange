package com.exchange.core.trading.protocol.dispatch

class FundsDispatchRead(
    val status: FundsDispatchReadStatus,
    entries: List<FundsOrderDispatch> = emptyList(),
    val matchingAppliedThrough: Long = 0,
    val issued: Long = 0,
    val requiredBytes: Long = 0,
    val nextSequence: Long? = null,
) {
    val entries: List<FundsOrderDispatch> = java.util.List.copyOf(entries)
}
