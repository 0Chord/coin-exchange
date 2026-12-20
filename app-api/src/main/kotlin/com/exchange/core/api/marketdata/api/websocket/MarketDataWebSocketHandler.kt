package com.exchange.core.api.marketdata.api.websocket

import com.exchange.core.api.marketdata.application.PublicMarketDataUseCase
import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.marketdata.candle.CandleInterval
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class MarketDataWebSocketHandler(
    private val marketData: PublicMarketDataUseCase,
    private val json: JsonMapper,
) : TextWebSocketHandler(),
    AutoCloseable {
    private val requests = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val connections = ConcurrentHashMap<String, MarketDataConnection>()
    private val availableConnections = Semaphore(MAX_CONNECTIONS)
    private val closed = AtomicBoolean(false)
    private val orderBooks = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("market-order-book").factory())
    private val candles = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("market-candles").factory())
    private val candleReader = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("market-candle-read").factory())
    private val candleReadPermit = Semaphore(1)
    private val writers = Executors.newVirtualThreadPerTaskExecutor()

    private var started = false

    @Synchronized
    fun start() {
        check(!closed.get()) { "closed market data handler cannot be restarted" }
        if (started) return
        try {
            orderBooks.scheduleWithFixedDelay(::publishOrderBooks, 0L, 100L, TimeUnit.MILLISECONDS)
            candles.scheduleWithFixedDelay(::publishCandles, 0L, 500L, TimeUnit.MILLISECONDS)
            candles.scheduleWithFixedDelay(::publishMarketRevisions, 0L, 1L, TimeUnit.SECONDS)
            orderBooks.scheduleAtFixedRate(::publishHeartbeat, 10L, 10L, TimeUnit.SECONDS)
            started = true
        } catch (failure: Throwable) {
            close()
            throw failure
        }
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

        val connection = MarketDataConnection(session)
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
            connection.error(request?.let(MarketDataSubscription::subscriptionId), "invalidSubscription")
            return
        }
        val access = marketData.access(subscription.marketId)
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
            publish(group, MarketDataTopic.ORDER_BOOK) { MarketDataUpdate.orderBook(marketData.orderBook(market)) }
        }
    }

    private fun publishMarketRevisions() {
        if (connections.isEmpty()) return
        val ready =
            try {
                marketData.catalog() as? PublicMarketCatalogRead.Ready
            } catch (_: RuntimeException) {
                null
            } ?: return
        if (ready.catalog.policyVersion == null) return
        val revisions = ready.catalog.markets.associate { it.marketId to checkNotNull(it.rules).marketRevision }
        connections.values.forEach { it.marketRevision(revisions) }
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

    /** 구독 취소 후에도 기존 읽기가 끝날 때까지 새 작업을 시작하지 않는다. */
    private fun readCandles(
        market: String,
        interval: CandleInterval,
    ): MarketDataUpdate {
        if (!candleReadPermit.tryAcquire()) return MarketDataUpdate.unavailable
        val query =
            try {
                candleReader.submit<MarketDataUpdate> {
                    try {
                        MarketDataUpdate.candles(marketData.candles(market, interval, CANDLE_COUNT))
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
            MarketDataUpdate.unavailable
        } catch (error: ExecutionException) {
            throw (error.cause as? RuntimeException ?: IllegalStateException("봉 읽기 실패", error))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            MarketDataUpdate.unavailable
        }
    }

    private fun subscribers(topic: MarketDataTopic): List<Pair<MarketDataConnection, MarketDataSubscription>> =
        connections.values.mapNotNull { connection ->
            connection.subscriptionFor(topic)?.let { connection to it }
        }

    private fun publish(
        recipients: List<Pair<MarketDataConnection, MarketDataSubscription>>,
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
        connections.values.forEach(MarketDataConnection::heartbeat)
    }

    private fun write(connection: MarketDataConnection) {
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
            } finally {
                connections.remove(session.id, connection)
                availableConnections.release()
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        orderBooks.shutdownNow()
        candles.shutdownNow()
        candleReader.shutdownNow()
        connections.values.forEach { connection -> connection.stop(CloseStatus.GOING_AWAY) }
        writers.shutdown()
    }

    private companion object {
        val logger = LoggerFactory.getLogger(MarketDataWebSocketHandler::class.java)
        const val CANDLE_COUNT = 60
        const val MAX_MESSAGE_BYTES = 4_096
        const val MAX_CONNECTIONS = 256
        const val SEND_TIMEOUT_MS = 2_000L
        const val CANDLE_READ_TIMEOUT_MS = 2_000L
    }
}
