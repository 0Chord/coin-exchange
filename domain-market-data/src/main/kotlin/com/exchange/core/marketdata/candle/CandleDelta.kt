package com.exchange.core.marketdata.candle

import java.math.BigInteger

@ConsistentCopyVisibility
data class CandleDelta internal constructor(
    val first: CandleEdge,
    val last: CandleEdge,
    val high: Long,
    val low: Long,
    val volume: BigInteger,
) {
    fun merge(other: CandleDelta): CandleDelta =
        CandleDelta(
            first = minOf(first, other.first),
            last = maxOf(last, other.last),
            high = maxOf(high, other.high),
            low = minOf(low, other.low),
            volume = volume + other.volume,
        )
}
