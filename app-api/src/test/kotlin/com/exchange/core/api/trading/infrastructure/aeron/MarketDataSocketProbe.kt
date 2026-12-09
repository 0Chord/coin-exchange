package com.exchange.core.api.trading.infrastructure.aeron

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals

internal class MarketDataSocketProbe(
    http: HttpClient,
    url: String,
    json: JsonMapper,
    receiveFrames: Boolean = true,
    observe: (JsonNode) -> Unit = {},
) : AutoCloseable {
    private val messages = LinkedBlockingDeque<JsonNode>()
    private val transportError = AtomicReference<Throwable?>()
    private val disconnected = CompletableFuture<Unit>()
    private val socket =
        http
            .newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .buildAsync(
                URI.create(url.replaceFirst("http://", "ws://") + "/api/trading/v3/market-data/ws"),
                object : WebSocket.Listener {
                    private val fragment = StringBuilder()

                    override fun onOpen(webSocket: WebSocket) {
                        if (receiveFrames) webSocket.request(1)
                    }

                    override fun onText(
                        webSocket: WebSocket,
                        data: CharSequence,
                        last: Boolean,
                    ): CompletionStage<*>? {
                        fragment.append(data)
                        if (last) {
                            val message = json.readTree(fragment.toString())
                            observe(message)
                            messages.addLast(message)
                            fragment.clear()
                        }
                        webSocket.request(1)
                        return null
                    }

                    override fun onClose(
                        webSocket: WebSocket,
                        statusCode: Int,
                        reason: String,
                    ): CompletionStage<*>? {
                        disconnected.complete(Unit)
                        return null
                    }

                    override fun onError(
                        webSocket: WebSocket,
                        error: Throwable,
                    ) {
                        transportError.set(error)
                        disconnected.complete(Unit)
                    }
                },
            ).get(5, TimeUnit.SECONDS)

    fun subscribe(
        id: String,
        interval: String = "1m",
        marketId: String = "BTC-USDT",
    ) {
        send(
            """{"op":"replaceSubscription","subscriptionId":"$id","marketId":"$marketId","topics":["orderBook","candles"],"interval":"$interval"}""",
        )
        val reply = messages.pollFirst(8, TimeUnit.SECONDS)
        checkNotNull(reply) { "구독 응답이 오지 않았습니다: ${transportError.get()}" }
        assertEquals("subscribed", reply.path("type").asString())
        assertEquals(id, reply.path("subscriptionId").asString())
    }

    fun send(message: String) {
        socket.sendText(message, true).get(5, TimeUnit.SECONDS)
    }

    fun receive(
        description: String,
        matches: (JsonNode) -> Boolean,
    ): JsonNode {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val deferred = ArrayList<JsonNode>()
        try {
            while (System.nanoTime() < deadline) {
                val message = messages.pollFirst(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: break
                if (matches(message)) return message
                deferred.add(message)
            }
            error("$description 수신 시간 초과. 최근 메시지: ${deferred.takeLast(6)}, 전송 오류: ${transportError.get()}")
        } finally {
            deferred.asReversed().forEach(messages::addFirst)
        }
    }

    fun awaitDisconnect() {
        disconnected.get(5, TimeUnit.SECONDS)
    }

    override fun close() {
        socket.abort()
    }
}
