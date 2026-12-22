package com.exchange.core.marketdata.candle

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class CandleIntervalTest {
    @Test
    fun `새해가 월요일이면 자정에 여덟 주기가 함께 바뀐다`() {
        val midnight = Instant.parse("2024-01-01T00:00:00Z")
        val starts =
            mapOf(
                CandleInterval.ONE_MINUTE to "2023-12-31T23:59:00Z",
                CandleInterval.FIVE_MINUTES to "2023-12-31T23:55:00Z",
                CandleInterval.FIFTEEN_MINUTES to "2023-12-31T23:45:00Z",
                CandleInterval.ONE_HOUR to "2023-12-31T23:00:00Z",
                CandleInterval.ONE_DAY to "2023-12-31T00:00:00Z",
                CandleInterval.ONE_WEEK to "2023-12-25T00:00:00Z",
                CandleInterval.ONE_MONTH to "2023-12-01T00:00:00Z",
                CandleInterval.ONE_YEAR to "2023-01-01T00:00:00Z",
            )

        for (interval in CandleInterval.entries) {
            val previous = Instant.parse(starts.getValue(interval))
            assertEquals(previous, interval.start(midnight.minusNanos(1)))
            assertEquals(midnight, interval.start(midnight))
            assertEquals(midnight, interval.shift(previous, 1))
            assertEquals(previous, interval.shift(midnight, -1))
        }
    }

    @Test
    fun `윤년 2월 말과 3월 초는 같은 주에 속해도 월봉은 다르다`() {
        val february = Instant.parse("2024-02-29T23:59:59Z")
        val march = Instant.parse("2024-03-01T00:00:00Z")
        assertEquals(CandleInterval.ONE_WEEK.start(february), CandleInterval.ONE_WEEK.start(march))
        assertEquals(Instant.parse("2024-02-01T00:00:00Z"), CandleInterval.ONE_MONTH.start(february))
        assertEquals(march, CandleInterval.ONE_MONTH.start(march))
        assertEquals(march, CandleInterval.ONE_MONTH.shift(CandleInterval.ONE_MONTH.start(february), 1))
    }
}
