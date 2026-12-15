package com.exchange.core.trading.protocol.dispatch

class FundsDispatchSnapshot(
    streams: List<FundsDispatchStreamSnapshot>,
    val dispatchEntries: Int,
    val dispatchBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
) {
    val streams: List<FundsDispatchStreamSnapshot> = java.util.List.copyOf(streams)

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchSnapshot && streams == other.streams && dispatchEntries == other.dispatchEntries &&
            dispatchBytes == other.dispatchBytes && activeOrders == other.activeOrders && activeBytes == other.activeBytes

    override fun hashCode(): Int = listOf(streams, dispatchEntries, dispatchBytes, activeOrders, activeBytes).hashCode()
}
