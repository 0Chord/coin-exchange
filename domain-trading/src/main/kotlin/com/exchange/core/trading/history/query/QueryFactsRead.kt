package com.exchange.core.trading.history.query

import java.util.Collections

class QueryFactsRead<T>(
    val status: QueryFactsReadStatus,
    entries: List<T> = emptyList(),
    val progress: QueryFactsProgress = QueryFactsProgress(0, 0, 0, 0),
    val requiredBytes: Long = 0,
    val nextSequence: Long? = null,
) {
    val entries: List<T> = Collections.unmodifiableList(entries.toList())
}
