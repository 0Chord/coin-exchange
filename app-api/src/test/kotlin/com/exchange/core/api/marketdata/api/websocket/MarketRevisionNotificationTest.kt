package com.exchange.core.api.marketdata.api.websocket

import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.web.socket.WebSocketSession
import kotlin.test.assertEquals

class MarketRevisionNotificationTest {
    @Test
    fun `구독 중인 거래쌍의 최신 버전만 전송하고 같은 버전은 다시 알리지 않는다`() {
        val connection = MarketDataConnection(mock(WebSocketSession::class.java))
        val market = "BTC-KRW"
        val first = MarketDataSubscription("a", market, setOf(MarketDataTopic.ORDER_BOOK), null)
        connection.replace(first)
        assertEquals("subscribed", connection.nextMessage()?.get("type"))
        connection.marketRevision(mapOf(market to "7"))
        connection.marketRevision(mapOf(market to "8", "PEPE-KRW" to "3"))
        assertEquals(mapOf("type" to "marketRevision", "marketId" to market, "marketRevision" to "8"), connection.nextMessage())
        connection.marketRevision(mapOf(market to "8"))
        connection.publish(first, MarketDataTopic.ORDER_BOOK, MarketDataUpdate.unavailable)
        assertEquals("status", connection.nextMessage()?.get("type"))
        connection.marketRevision(mapOf(market to "9"))
        val second = first.copy(id = "b", marketId = "PEPE-KRW")
        connection.replace(second)
        assertEquals("subscribed", connection.nextMessage()?.get("type"))
        connection.publish(second, MarketDataTopic.ORDER_BOOK, MarketDataUpdate.unavailable)
        assertEquals("status", connection.nextMessage()?.get("type"))
    }
}
