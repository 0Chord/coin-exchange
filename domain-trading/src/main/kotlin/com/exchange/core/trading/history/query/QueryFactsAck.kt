package com.exchange.core.trading.history.query

data class QueryFactsAck(
    val status: QueryFactsAckStatus,
    val retiredThrough: Long,
)
