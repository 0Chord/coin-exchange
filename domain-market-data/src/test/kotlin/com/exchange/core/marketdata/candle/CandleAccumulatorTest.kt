package com.exchange.core.marketdata.candle

import java.math.BigInteger
import java.time.Instant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CandleAccumulatorTest {
    @Test
    fun `같은 시각에 체결되면 입력 순서와 관계없이 엔진 순번으로 시가와 종가를 정한다`() {
        val at = Instant.parse("2024-02-29T23:59:59Z")
        val trades = listOf(CandleEdge(at, 4, 115), CandleEdge(at, 2, 105), CandleEdge(at, 5, 108), CandleEdge(at, 3, 90))

        for (order in listOf(trades, trades.reversed())) {
            val candles = CandleAccumulator()
            assertTrue(candles.isEmpty())
            order.forEach { candles.addTrade(it.occurredAt, it.engineSequence, it.price, Long.MAX_VALUE) }
            val previous = candles.buckets(CandleInterval.ONE_MINUTE)
            candles.addTrade(at, 6, 96, 1)
            val minute = previous.values.single()
            assertEquals(105L, minute.first.price)
            assertEquals(108L, minute.last.price)
            assertEquals(115L, minute.high)
            assertEquals(90L, minute.low)
            assertEquals(BigInteger.valueOf(Long.MAX_VALUE) * BigInteger.valueOf(4), minute.volume)
            val updated = candles.buckets(CandleInterval.ONE_MINUTE).values.single()
            assertEquals(96L, updated.last.price)
        }
    }

    @Test
    fun `서로 다른 페이지를 합친 결과가 모든 주기에서 전체 체결을 정렬한 값과 같다`() {
        val start = Instant.parse("2023-12-31T23:52:00Z")
        val trades =
            List(1_033) { i ->
                CandleEdge(start.plusSeconds(i.toLong()), i + 1L, 100L + i % 19)
            }.shuffled(Random(361))

        fun accumulate(page: List<CandleEdge>): CandleAccumulator {
            val candles = CandleAccumulator()
            page.forEach { candles.addTrade(it.occurredAt, it.engineSequence, it.price, it.engineSequence) }
            return candles
        }

        val all = accumulate(trades)
        val pages = trades.chunked(512).map(::accumulate)
        for (interval in CandleInterval.entries) {
            val combined = mutableMapOf<Instant, CandleDelta>()
            for (page in pages) {
                for ((bucket, delta) in page.buckets(interval)) {
                    combined.merge(bucket, delta, CandleDelta::merge)
                }
            }
            assertEquals(all.buckets(interval), combined, interval.code)

            val expected = trades.groupBy { interval.start(it.occurredAt) }
            assertEquals(expected.keys, combined.keys)
            for ((bucket, rows) in expected) {
                val actual = combined.getValue(bucket)
                val byTime = rows.sortedBy { it.occurredAt }
                assertEquals(byTime.first(), actual.first)
                assertEquals(byTime.last(), actual.last)
                assertEquals(rows.maxOf { it.price }, actual.high)
                assertEquals(rows.minOf { it.price }, actual.low)
                assertEquals(rows.sumOf { it.engineSequence.toBigInteger() }, actual.volume)
            }
        }
    }
}
