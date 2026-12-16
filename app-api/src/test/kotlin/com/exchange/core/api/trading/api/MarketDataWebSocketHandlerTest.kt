package com.exchange.core.api.trading.api

import com.exchange.core.api.marketdata.api.websocket.MarketDataWebSocketHandler
import com.exchange.core.api.marketdata.application.PublicMarketDataUseCase
import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.PublicOrderBookLevel
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketMessage
import org.springframework.web.socket.WebSocketSession
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MarketDataWebSocketHandlerTest {
    private val json = JsonMapper.builder().build()

    @Test
    fun `시세 전송 시작과 종료는 반복할 수 있고 종료 후 재시작은 거절한다`() {
        val handler = testHandler(::legacyMarketAccess, { book(1) }, { _, interval, _ -> candles(interval) })
        handler.use {
            handler.start()
            handler.start()
        }
        handler.close()
        assertFailsWith<IllegalStateException> { handler.start() }
    }

    @Test
    fun `조회 중 구독을 바꿔도 이전 봉은 제외하고 승인 뒤 새 구간을 보낸다`() {
        val firstRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val outgoing = LinkedBlockingQueue<JsonNode>()
        val browser = session("browser") { outgoing.add(it) }
        val handler =
            testHandler(
                ::legacyMarketAccess,
                { book(103) },
                { _, interval, count ->
                    assertEquals(60, count)
                    if (interval == CandleInterval.ONE_MINUTE) {
                        firstRead.countDown()
                        check(releaseRead.await(5, TimeUnit.SECONDS))
                    }
                    candles(interval)
                },
            )
        handler.use {
            handler.start()
            try {
                handler.afterConnectionEstablished(browser)
                handler.handleMessage(browser, subscribe("s1", topics = """"candles"""", interval = "1m"))
                assertEquals("s1", outgoing.next().path("subscriptionId").asString())
                assertTrue(firstRead.await(5, TimeUnit.SECONDS))
                handler.handleMessage(browser, subscribe("s2", topics = """"candles"""", interval = "5m"))
                val ack = outgoing.next()
                assertEquals("subscribed", ack.path("type").asString())
                assertEquals("s2", ack.path("subscriptionId").asString())
                releaseRead.countDown()
                val snapshot = outgoing.next()
                assertEquals("s2", snapshot.path("subscriptionId").asString())
                assertEquals("5m", snapshot.path("interval").asString())
                assertEquals("lagging", snapshot.path("state").asString())
                assertEquals(json.readTree("[]"), snapshot.path("candles"))
            } finally {
                releaseRead.countDown()
            }
        }
    }

    @Test
    fun `봉 조회가 반환하지 않아도 상태와 호가를 보내고 새 조회를 쌓지 않는다`() {
        val firstRead = CountDownLatch(1)
        val extraRead = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val reads = AtomicInteger()
        val bookSequence = AtomicLong(100)
        val outgoing = LinkedBlockingQueue<JsonNode>()
        val browser = session("browser") { outgoing.add(it) }
        val handler =
            testHandler(
                ::legacyMarketAccess,
                { book(bookSequence.get()) },
                { _, interval, _ ->
                    if (reads.incrementAndGet() == 1) {
                        firstRead.countDown()
                        check(unblock.await(8, TimeUnit.SECONDS))
                    } else {
                        extraRead.countDown()
                    }
                    candles(interval)
                },
            )
        handler.use {
            handler.start()
            try {
                handler.afterConnectionEstablished(browser)
                handler.handleMessage(browser, subscribe("s1", topics = """"orderBook","candles""""))
                assertEquals("subscribed", outgoing.next().path("type").asString())
                assertTrue(firstRead.await(5, TimeUnit.SECONDS))
                val initialBook = outgoing.next()
                assertEquals("100", initialBook.path("asOfMatchingResultSequence").asString())
                val unavailable = outgoing.next()
                assertEquals("candles", unavailable.path("topic").asString())
                assertEquals("unavailable", unavailable.path("state").asString())

                bookSequence.set(101)
                assertEquals("101", outgoing.next().path("asOfMatchingResultSequence").asString())
                assertFalse(extraRead.await(650, TimeUnit.MILLISECONDS))
                unblock.countDown()
                assertTrue(extraRead.await(5, TimeUnit.SECONDS))
                assertEquals("snapshot", outgoing.next().path("type").asString())
            } finally {
                unblock.countDown()
            }
        }
    }

    @Test
    fun `느린 송신기는 미전송 호가를 하나로 합치고 다른 구독의 공유 조회를 막지 않는다`() {
        val reads = AtomicInteger()
        val sequence = AtomicLong(100)
        val sending = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slowFrames = LinkedBlockingQueue<JsonNode>()
        val slowClosed = LinkedBlockingQueue<CloseStatus>()
        val slow =
            session("slow", onClose = { slowClosed.add(it) }) { frame ->
                when (frame.path("asOfMatchingResultSequence").asString()) {
                    "100" -> {
                        sending.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }

                    "104" -> {
                        throw SocketTimeoutException("시험 전송 기한 초과")
                    }
                }
                slowFrames.add(frame)
            }
        val normalFrames = List(100) { LinkedBlockingQueue<JsonNode>() }
        val normal = normalFrames.mapIndexed { index, frames -> session("normal-$index") { frames.add(it) } }
        val handler =
            testHandler(
                ::legacyMarketAccess,
                {
                    reads.incrementAndGet()
                    book(sequence.get())
                },
                { _, interval, _ -> candles(interval) },
            )
        handler.use {
            handler.start()
            try {
                handler.afterConnectionEstablished(slow)
                val orderBook = """"orderBook""""
                handler.handleMessage(slow, subscribe("slow-1", topics = orderBook))
                assertEquals("subscribed", slowFrames.next().path("type").asString())
                assertTrue(sending.await(5, TimeUnit.SECONDS))

                normal.forEachIndexed { index, client ->
                    handler.afterConnectionEstablished(client)
                    handler.handleMessage(client, subscribe("normal-$index", topics = orderBook))
                }
                normalFrames.forEach { frames ->
                    assertEquals("subscribed", frames.next().path("type").asString())
                    assertEquals("100", frames.next().path("asOfMatchingResultSequence").asString())
                }
                val readsBefore = reads.get()
                for (next in 101L..103L) {
                    sequence.set(next)
                    normalFrames.forEach { frames ->
                        assertEquals(next.toString(), frames.next().path("asOfMatchingResultSequence").asString())
                    }
                }
                assertTrue(reads.get() - readsBefore < normal.size)
                release.countDown()
                assertEquals("100", slowFrames.next().path("asOfMatchingResultSequence").asString())
                assertEquals("103", slowFrames.next().path("asOfMatchingResultSequence").asString())
                sequence.set(104)
                assertEquals(CloseStatus.SERVER_ERROR, slowClosed.poll(5, TimeUnit.SECONDS))
                normalFrames.forEach { frames ->
                    assertEquals("104", frames.next().path("asOfMatchingResultSequence").asString())
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `미활성과 목록 장애의 구독 오류 뒤 기존 마켓을 유지하고 새 마켓의 전체 호가를 받는다`() {
        val available = AtomicBoolean(true)
        val btcSequence = AtomicLong(100L)
        val outgoing = LinkedBlockingQueue<JsonNode>()
        val browser = session("browser") { outgoing.add(it) }
        val supported = setOf("BTC-USDT", "SUI-KRW")
        val handler =
            testHandler(
                { market ->
                    when {
                        !available.get() -> PublicMarketAccess.CATALOG_UNAVAILABLE
                        market in supported -> PublicMarketAccess.ACTIVE
                        else -> PublicMarketAccess.UNKNOWN
                    }
                },
                { market -> book(if (market == "BTC-USDT") btcSequence.get() else 1L).copy(marketId = market) },
                { _, interval, _ -> candles(interval) },
            )

        handler.use {
            handler.start()
            handler.afterConnectionEstablished(browser)
            val orderBook = """"orderBook""""
            handler.handleMessage(browser, subscribe("btc", topics = orderBook))
            assertEquals("subscribed", outgoing.next().path("type").asString())
            assertEquals("100", outgoing.next().path("asOfMatchingResultSequence").asString())

            handler.handleMessage(browser, subscribe("unknown", topics = orderBook, market = "SUI-BTC"))
            val invalid = outgoing.next()
            assertEquals("unknown", invalid.path("subscriptionId").asString())
            assertEquals("invalidSubscription", invalid.path("code").asString())

            available.set(false)
            handler.handleMessage(browser, subscribe("unavailable", topics = orderBook, market = "SUI-KRW"))
            assertEquals("marketCatalogUnavailable", outgoing.next().path("code").asString())
            btcSequence.set(101L)
            val retained = outgoing.next()
            assertEquals("btc", retained.path("subscriptionId").asString())
            assertEquals("101", retained.path("asOfMatchingResultSequence").asString())

            available.set(true)
            handler.handleMessage(browser, subscribe("sui", topics = orderBook, market = "SUI-KRW"))
            assertEquals("subscribed", outgoing.next().path("type").asString())
            val switched = outgoing.next()
            assertEquals("sui", switched.path("subscriptionId").asString())
            assertEquals("1", switched.path("asOfMatchingResultSequence").asString())
        }
    }

    private fun legacyMarketAccess(market: String): PublicMarketAccess =
        if (market == "BTC-USDT") PublicMarketAccess.ACTIVE else PublicMarketAccess.UNKNOWN

    private fun session(
        id: String,
        onClose: (CloseStatus) -> Unit = {},
        send: (JsonNode) -> Unit,
    ): WebSocketSession {
        val session = mock(WebSocketSession::class.java)
        `when`(session.id).thenReturn(id)
        `when`(session.isOpen).thenReturn(true)
        doAnswer { invocation ->
            onClose(invocation.getArgument(0))
            null
        }.`when`(session).close(any(CloseStatus::class.java))
        doAnswer { invocation ->
            send(json.readTree(invocation.getArgument<TextMessage>(0).payload))
            null
        }.`when`(session).sendMessage(any(WebSocketMessage::class.java))
        return session
    }

    private fun subscribe(
        id: String,
        topics: String,
        interval: String = "1m",
        market: String = "BTC-USDT",
    ): TextMessage =
        TextMessage(
            """{"op":"replaceSubscription","subscriptionId":"$id","marketId":"$market","topics":[$topics],"interval":"$interval"}""",
        )

    private fun book(sequence: Long): PublicOrderBookQueryResult =
        PublicOrderBookQueryResult(
            OrderQueryCode.ORDER_BOOK_FOUND,
            "BTC-USDT",
            sequence,
            listOf(PublicOrderBookLevel(67_248_400_000L, "7400000")),
            emptyList(),
        )

    private fun candles(interval: CandleInterval): CandleQueryWindow =
        CandleQueryWindow(
            Instant.EPOCH,
            interval.shift(Instant.EPOCH, 60),
            CandleQueryResult(
                OrderQueryCode.CANDLES_FOUND,
                "BTC-USDT",
                interval.code,
                9,
                10,
                emptyList(),
            ),
        )

    private fun LinkedBlockingQueue<JsonNode>.next(): JsonNode = assertNotNull(poll(5, TimeUnit.SECONDS), "WebSocket 프레임을 받지 못했습니다")

    private fun testHandler(
        accessFor: (String) -> PublicMarketAccess,
        readBook: (String) -> PublicOrderBookQueryResult,
        readCandles: (String, CandleInterval, Int) -> CandleQueryWindow,
    ): MarketDataWebSocketHandler =
        MarketDataWebSocketHandler(
            object : PublicMarketDataUseCase {
                override fun access(market: String) = accessFor(market)

                override fun orderBook(market: String) = readBook(market)

                override fun candles(
                    market: String,
                    interval: CandleInterval,
                    count: Int,
                ) = readCandles(market, interval, count)

                override fun latestTrade(market: String): Nothing = error("unexpected ticker request")

                override fun catalog(): Nothing = error("unexpected catalog request")
            },
            json,
        )
}
