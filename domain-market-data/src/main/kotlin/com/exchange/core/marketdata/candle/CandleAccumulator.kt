package com.exchange.core.marketdata.candle

import java.math.BigInteger
import java.time.Instant

/** 한 마켓의 정산 체결을 분봉으로 모은 뒤 요청한 주기의 경계로 다시 묶는다. */
class CandleAccumulator {
    private val minutes = linkedMapOf<Instant, CandleDelta>()

    fun isEmpty(): Boolean = minutes.isEmpty()

    fun addTrade(
        occurredAt: Instant,
        engineSequence: Long,
        price: Long,
        quantity: Long,
    ) {
        val minute = CandleInterval.ONE_MINUTE.start(occurredAt)
        val edge = CandleEdge(occurredAt, engineSequence, price)
        val trade = CandleDelta(edge, edge, price, price, BigInteger.valueOf(quantity))
        minutes[minute] = minutes[minute]?.merge(trade) ?: trade
    }

    fun buckets(interval: CandleInterval): Map<Instant, CandleDelta> {
        if (interval == CandleInterval.ONE_MINUTE) return minutes.toMap()
        return buildMap {
            for ((minute, delta) in minutes) {
                val start = interval.start(minute)
                this[start] = get(start)?.merge(delta) ?: delta
            }
        }
    }
}
