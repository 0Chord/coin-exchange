package com.exchange.core.trading.history

/** 보관 중인 Java 객체 수이며, 전체 영속 이력이나 현재 업무 상태와는 별개다. */
data class TradingHistoryRetention(
    val lastOrdinal: Long,
    val durableOrdinal: Long,
    val stagedBatches: Int,
    val retainedRequests: Int,
    val retainedAdmissions: Int,
    val retainedReservations: Int,
    val retainedTransactions: Int,
    val retainedTransactionIds: Int,
    val retainedSourceEventIds: Int,
    val retainedPreparations: Int,
    val pendingOrders: Int,
    val activeOrders: Int,
    val retainedCompletions: Int = 0,
)
