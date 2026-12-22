package com.exchange.core.trading.protocol.dispatch

class FundsDispatchStreamSnapshot(
    val stream: FundsDispatchStream,
    val issued: Long,
    val matchingAppliedThrough: Long,
    outstanding: List<FundsOrderDispatch>,
    val dispatchBytes: Long,
    val activeOrders: Int,
    val activeBytes: Long,
) {
    val outstanding: List<FundsOrderDispatch> = java.util.List.copyOf(outstanding)

    override fun equals(other: Any?): Boolean =
        other is FundsDispatchStreamSnapshot && stream == other.stream && issued == other.issued &&
            matchingAppliedThrough == other.matchingAppliedThrough && outstanding == other.outstanding &&
            dispatchBytes == other.dispatchBytes && activeOrders == other.activeOrders && activeBytes == other.activeBytes

    override fun hashCode(): Int =
        listOf(stream, issued, matchingAppliedThrough, outstanding, dispatchBytes, activeOrders, activeBytes).hashCode()
}
