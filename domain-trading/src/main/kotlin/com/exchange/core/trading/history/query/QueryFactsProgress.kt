package com.exchange.core.trading.history.query

data class QueryFactsProgress(
    val issued: Long,
    val retiredThrough: Long,
    val retainedEntries: Int,
    val retainedBytes: Long,
)
