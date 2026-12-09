package com.exchange.core.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScaledNumbersTest {
    @Test
    fun `가격은 최소 단위 정수를 보관하고 가격순으로 비교한다`() {
        val price = Price(50_000_000)

        assertEquals(50_000_000L, price.value)
        assertTrue(Price(1) < price)
    }

    @Test
    fun `0과 음수는 가격으로 만들 수 없다`() {
        assertFailsWith<IllegalArgumentException> { Price(0) }
        assertFailsWith<IllegalArgumentException> { Price(-1) }
    }

    @Test
    fun `수량 0은 잔량이 없는 상태다`() {
        assertEquals(Quantity(0), Quantity.ZERO)
        assertTrue(Quantity.ZERO.isZero())
        assertFalse(Quantity(1).isZero())
        assertTrue(Quantity.ZERO < Quantity(1))
    }

    @Test
    fun `음수 수량은 거절한다`() {
        assertFailsWith<IllegalArgumentException> { Quantity(-1) }
    }

    @Test
    fun `두 수량을 합치고 전부 빼면 잔량이 0이다`() {
        val total = Quantity(2) + Quantity(3)

        assertEquals(Quantity(5), total)
        assertEquals(Quantity(3), total - Quantity(2))
        assertEquals(Quantity.ZERO, total - Quantity(5))
    }

    @Test
    fun `수량의 합은 Long 최댓값까지 허용한다`() {
        val maximum = Quantity(Long.MAX_VALUE - 1) + Quantity(1)

        assertEquals(Quantity(Long.MAX_VALUE), maximum)
        assertFailsWith<IllegalArgumentException> { maximum + Quantity(1) }
    }

    @Test
    fun `현재 수량보다 많이 빼면 거절한다`() {
        assertFailsWith<IllegalArgumentException> { Quantity(4) - Quantity(5) }
    }

    @Test
    fun `금액은 0을 허용하고 금액순으로 비교한다`() {
        val amount = Amount(5_000_000)

        assertEquals(5_000_000L, amount.value)
        assertEquals(Amount(0), Amount.ZERO)
        assertTrue(Amount.ZERO.isZero())
        assertFalse(amount.isZero())
        assertTrue(Amount.ZERO < amount)
    }

    @Test
    fun `음수 금액은 거절한다`() {
        assertFailsWith<IllegalArgumentException> { Amount(-1) }
    }

    @Test
    fun `숫자 타입의 문자열에는 정수값이 그대로 담긴다`() {
        assertEquals("50000000", Price(50_000_000).toString())
        assertEquals("10000000", Quantity(10_000_000).toString())
        assertEquals("5000000", Amount(5_000_000).toString())
    }
}
