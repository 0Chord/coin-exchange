package com.exchange.core.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IdentifiersTest {
    @Test
    fun `식별자는 입력 문자열을 그대로 보관한다`() {
        val marketId = MarketId("BTC-USDT")
        val orderId = OrderId("Order-123")
        val userId = UserId("Demo-User")
        val assetId = AssetId("USDT")

        assertEquals("BTC-USDT", marketId.value)
        assertEquals("Order-123", orderId.value)
        assertEquals("Demo-User", userId.value)
        assertEquals("USDT", assetId.value)
        assertEquals("BTC-USDT", marketId.toString())
        assertEquals("Order-123", orderId.toString())
        assertEquals("Demo-User", userId.toString())
        assertEquals("USDT", assetId.toString())
    }

    @Test
    fun `빈 문자열과 공백뿐인 문자열은 식별자로 만들 수 없다`() {
        for (blank in listOf("", " \t")) {
            assertFailsWith<IllegalArgumentException> { MarketId(blank) }
            assertFailsWith<IllegalArgumentException> { OrderId(blank) }
            assertFailsWith<IllegalArgumentException> { UserId(blank) }
            assertFailsWith<IllegalArgumentException> { AssetId(blank) }
        }
    }
}
