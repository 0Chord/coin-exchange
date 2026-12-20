package com.exchange.core.marketdata.candle

import java.time.Instant

data class CandleEdge(
    val occurredAt: Instant,
    val engineSequence: Long,
    val price: Long,
) : Comparable<CandleEdge> {
    override fun compareTo(other: CandleEdge): Int {
        val timeOrder = occurredAt.compareTo(other.occurredAt)
        return if (timeOrder != 0) timeOrder else engineSequence.compareTo(other.engineSequence)
    }
}
