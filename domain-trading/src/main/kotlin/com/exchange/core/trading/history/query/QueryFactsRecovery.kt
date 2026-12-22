package com.exchange.core.trading.history.query

import java.util.Collections

class QueryFactsRecovery<T>(
    val issued: Long,
    val retiredThrough: Long,
    entries: List<T>,
    val retainedBytes: Long,
) {
    val entries: List<T> = Collections.unmodifiableList(entries.toList())
}
