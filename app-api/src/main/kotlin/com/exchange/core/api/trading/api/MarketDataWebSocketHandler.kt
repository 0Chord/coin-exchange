package com.exchange.core.api.trading.api

import com.exchange.core.api.trading.application.CandleInterval
import com.exchange.core.api.trading.application.CandleQueryWindow
import com.exchange.core.api.trading.application.PublicMarketAccess
import com.exchange.core.api.trading.application.PublicOrderBookQueryResult
import jakarta.websocket.Session
import org.apache.tomcat.websocket.Constants
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import org.springframework.web.socket.BinaryMessage
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.adapter.NativeWebSocketSession
import org.springframework.web.socket.handler.TextWebSocketHandler
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class MarketDataWebSocketHandler(
    private val marketAccess: (String) -> PublicMarketAccess,
    private val orderBookQuery: (String) -> PublicOrderBookQueryResult,
    private val candleQuery: (String, CandleInterval, Int) -> CandleQueryWindow,
    private val json: JsonMapper,
) : TextWebSocketHandler(),
    AutoCloseable {
    private val requests = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val connections = ConcurrentHashMap<String, Connection>()
    private val availableConnections = Semaphore(MAX_CONNECTIONS)
    private val closed = AtomicBoolean(false)
    private val orderBooks = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("market-order-book").factory())
    private val candles = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("market-candles").factory())
    private val candleReader = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("market-candle-read").factory())
    private val candleReadPermit = Semaphore(1)
    private val writers = Executors.newVirtualThreadPerTaskExecutor()

    init {
        orderBooks.scheduleWithFixedDelay(::publishOrderBooks, 0L, 100L, TimeUnit.MILLISECONDS)
        candles.scheduleWithFixedDelay(::publishCandles, 0L, 500L, TimeUnit.MILLISECONDS)
        orderBooks.scheduleAtFixedRate(::publishHeartbeat, 10L, 10L, TimeUnit.SECONDS)
    }

    override fun afterConnectionEstablished(session: WebSocketSession) {
        if (closed.get() || !availableConnections.tryAcquire()) {
            session.close(CloseStatus.SERVICE_OVERLOAD)
            return
        }
        session.textMessageSizeLimit = MAX_MESSAGE_BYTES
        session.binaryMessageSizeLimit = MAX_MESSAGE_BYTES
        val native = (session as? NativeWebSocketSession)?.getNativeSession(Session::class.java)
        native?.userProperties?.set(Constants.BLOCKING_SEND_TIMEOUT_PROPERTY, SEND_TIMEOUT_MS)
        native?.userProperties?.set(Constants.SESSION_CLOSE_TIMEOUT_PROPERTY, SEND_TIMEOUT_MS)

        val connection = Connection(session)
        connections[session.id] = connection
        if (closed.get()) connection.stop(CloseStatus.GOING_AWAY)
        try {
            writers.execute { write(connection) }
        } catch (_: RejectedExecutionException) {
            connections.remove(session.id, connection)
            availableConnections.release()
            session.close(CloseStatus.GOING_AWAY)
        }
    }

    override fun handleTextMessage(
        session: WebSocketSession,
        message: TextMessage,
    ) {
        val connection = connections[session.id] ?: return
        if (message.payloadLength > MAX_MESSAGE_BYTES || !connection.acceptMessage(System.nanoTime())) {
            connection.stop(CloseStatus.POLICY_VIOLATION)
            return
        }
        val request =
            try {
                requests.readTree(message.payload)
            } catch (_: JacksonException) {
                null
            }
        val subscription = request?.let(MarketDataSubscription::read)
        if (subscription == null) {
            connection.error(request?.subscriptionId(), "invalidSubscription")
            return
        }
        val access = marketAccess(subscription.marketId)
        if (access == PublicMarketAccess.ACTIVE && connection.replace(subscription)) return
        val code = if (access == PublicMarketAccess.CATALOG_UNAVAILABLE) "marketCatalogUnavailable" else "invalidSubscription"
        connection.error(subscription.id, code)
    }

    override fun handleBinaryMessage(
        session: WebSocketSession,
        message: BinaryMessage,
    ) {
        connections[session.id]?.stop(CloseStatus.NOT_ACCEPTABLE)
    }

    override fun handleTransportError(
        session: WebSocketSession,
        exception: Throwable,
    ) {
        connections[session.id]?.stop(CloseStatus.SERVER_ERROR)
    }

    override fun afterConnectionClosed(
        session: WebSocketSession,
        status: CloseStatus,
    ) {
        connections[session.id]?.stop(status)
    }

    private fun publishOrderBooks() {
        val groups = subscribers(MarketDataTopic.ORDER_BOOK).groupBy { (_, subscription) -> subscription.marketId }
        for ((market, group) in groups) {
            publish(group, MarketDataTopic.ORDER_BOOK) { MarketDataUpdate.orderBook(orderBookQuery(market)) }
        }
    }

    private fun publishCandles() {
        val groups =
            subscribers(MarketDataTopic.CANDLES).groupBy { (_, subscription) ->
                subscription.marketId to checkNotNull(subscription.interval)
            }
        for ((key, group) in groups) {
            val (market, interval) = key
            publish(group, MarketDataTopic.CANDLES) { readCandles(market, interval) }
        }
    }

    private fun readCandles(
        market: String,
        interval: CandleInterval,
    ): MarketDataUpdate {
        if (!candleReadPermit.tryAcquire()) return MarketDataUpdate.unavailable
        val query =
            try {
                candleReader.submit<MarketDataUpdate> {
                    try {
                        MarketDataUpdate.candles(candleQuery(market, interval, CANDLE_COUNT))
                    } finally {
                        candleReadPermit.release()
                    }
                }
            } catch (_: RejectedExecutionException) {
                candleReadPermit.release()
                return MarketDataUpdate.unavailable
            }
        return try {
            query.get(CANDLE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // JDBC가 아직 반환하지 않았다면 그 작업이 끝날 때까지 새 읽기를 만들지 않는다.
            MarketDataUpdate.unavailable
        } catch (error: ExecutionException) {
            throw (error.cause as? RuntimeException ?: IllegalStateException("봉 읽기 실패", error))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            MarketDataUpdate.unavailable
        }
    }

    private fun subscribers(topic: MarketDataTopic): List<Pair<Connection, MarketDataSubscription>> =
        connections.values.mapNotNull { connection ->
            connection.subscriptionFor(topic)?.let { connection to it }
        }

    private fun publish(
        recipients: List<Pair<Connection, MarketDataSubscription>>,
        topic: MarketDataTopic,
        read: () -> MarketDataUpdate,
    ) {
        val update =
            try {
                read()
            } catch (_: DataAccessException) {
                MarketDataUpdate.unavailable
            } catch (_: TransactionException) {
                MarketDataUpdate.unavailable
            } catch (error: RuntimeException) {
                logger.warn("공개 시세 읽기 실패: {}", topic.code, error)
                MarketDataUpdate.unavailable
            }
        for ((connection, subscription) in recipients) {
            connection.publish(subscription, topic, update)
        }
    }

    private fun publishHeartbeat() {
        connections.values.forEach(Connection::heartbeat)
    }

    private fun write(connection: Connection) {
        val session = connection.session
        try {
            while (true) {
                val message = connection.nextMessage() ?: break
                session.sendMessage(TextMessage(json.writeValueAsString(message)))
            }
        } catch (_: IOException) {
            connection.stop(CloseStatus.SERVER_ERROR)
        } catch (_: IllegalStateException) {
            connection.stop(CloseStatus.SERVER_ERROR)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            try {
                if (session.isOpen) session.close(connection.closeStatus())
            } catch (_: IOException) {
                // 송신 중 연결이 끊어진 경우 정리만 계속한다.
            } finally {
                connections.remove(session.id, connection)
                availableConnections.release()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        orderBooks.shutdownNow()
        candles.shutdownNow()
        candleReader.shutdownNow()
        connections.values.forEach { connection -> connection.stop(CloseStatus.GOING_AWAY) }
        writers.shutdown()
    }

    private class Connection(
        val session: WebSocketSession,
    ) {
        private val lock = Any()
        private val wake = ArrayBlockingQueue<Unit>(1)
        private val controls = ArrayDeque<Map<String, Any>>()
        private val pending = LinkedHashMap<MarketDataTopic, MarketDataUpdate>()
        private val published = mutableMapOf<MarketDataTopic, MarketDataUpdate>()
        private var subscription: MarketDataSubscription? = null
        private var heartbeat = false
        private var closing: CloseStatus? = null
        private var rateWindow = System.nanoTime()
        private var requests = 0

        fun acceptMessage(now: Long): Boolean =
            synchronized(lock) {
                if (now - rateWindow >= TimeUnit.SECONDS.toNanos(1)) {
                    rateWindow = now
                    requests = 0
                }
                closing == null && requests++ < MAX_REQUESTS_PER_SECOND
            }

        fun replace(next: MarketDataSubscription): Boolean =
            synchronized(lock) {
                if (closing != null || subscription?.id == next.id) return false
                if (controls.size == MAX_CONTROL_FRAMES) {
                    stop(CloseStatus.POLICY_VIOLATION)
                    return false
                }
                subscription = next
                pending.clear()
                published.clear()
                controls.addLast(mapOf("type" to "subscribed", "subscriptionId" to next.id))
                wake.offer(Unit)
                true
            }

        fun error(
            subscriptionId: String?,
            code: String,
        ) {
            synchronized(lock) {
                if (closing != null) return
                if (controls.size == MAX_CONTROL_FRAMES) {
                    stop(CloseStatus.POLICY_VIOLATION)
                    return
                }
                val message = mutableMapOf("type" to "error", "code" to code)
                if (subscriptionId != null) message["subscriptionId"] = subscriptionId
                controls.addLast(message)
                wake.offer(Unit)
            }
        }

        fun subscriptionFor(topic: MarketDataTopic): MarketDataSubscription? =
            synchronized(lock) {
                subscription?.takeIf { closing == null && topic in it.topics }
            }

        fun publish(
            target: MarketDataSubscription,
            topic: MarketDataTopic,
            update: MarketDataUpdate,
        ) {
            synchronized(lock) {
                if (closing != null || target !== subscription || published[topic] == update) return
                published[topic] = update
                pending[topic] = update
                wake.offer(Unit)
            }
        }

        fun heartbeat() {
            synchronized(lock) {
                if (closing != null) return
                heartbeat = true
                wake.offer(Unit)
            }
        }

        fun nextMessage(): Map<String, Any>? {
            while (true) {
                synchronized(lock) {
                    if (closing != null) return null
                    controls.removeFirstOrNull()?.let { return it }
                    if (heartbeat) {
                        heartbeat = false
                        return mapOf("type" to "heartbeat")
                    }
                    val topic = pending.keys.firstOrNull()
                    if (topic != null) {
                        val update = checkNotNull(pending.remove(topic))
                        return update.fields() + mapOf("subscriptionId" to checkNotNull(subscription).id, "topic" to topic.code)
                    }
                }
                wake.take()
            }
        }

        fun stop(status: CloseStatus) {
            synchronized(lock) {
                if (closing != null) return
                closing = status
                wake.offer(Unit)
            }
        }

        fun closeStatus(): CloseStatus = synchronized(lock) { closing ?: CloseStatus.GOING_AWAY }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(MarketDataWebSocketHandler::class.java)
        const val CANDLE_COUNT = 60
        const val MAX_MESSAGE_BYTES = 4_096
        const val MAX_REQUESTS_PER_SECOND = 20
        const val MAX_CONTROL_FRAMES = 16
        const val MAX_CONNECTIONS = 256
        const val SEND_TIMEOUT_MS = 2_000L
        const val CANDLE_READ_TIMEOUT_MS = 2_000L
    }
}
