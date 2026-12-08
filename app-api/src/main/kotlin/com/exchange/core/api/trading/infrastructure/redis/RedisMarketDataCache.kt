package com.exchange.core.api.trading.infrastructure.redis

import com.exchange.core.api.trading.application.Candle
import com.exchange.core.api.trading.application.CandleInterval
import com.exchange.core.api.trading.application.CandleQueryResult
import com.exchange.core.api.trading.application.CandleQueryWindow
import com.exchange.core.api.trading.application.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.OrderQueryCode
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.PublicOrderBookQueryResult
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.RedisException
import io.lettuce.core.RedisURI
import io.lettuce.core.SetArgs
import io.lettuce.core.SocketOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 확정된 시세의 최신 전체값만 보관한다. 연결은 첫 읽기 또는 쓰기에 연다. */
internal class RedisMarketDataCache(
    url: String,
    namespace: OrderQueryNamespace,
    private val json: JsonMapper,
) : AutoCloseable {
    private val prefix = "exchange:market-data:v1:${namespace.fundsLineage.high}:${namespace.fundsLineage.low}"
    private val client = RedisClient.create(RedisURI.create(url).apply { timeout = COMMAND_TIMEOUT })
    private val lock = ReentrantLock()

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null
    private var closed = false

    init {
        client.options =
            ClientOptions
                .builder()
                .socketOptions(SocketOptions.builder().connectTimeout(COMMAND_TIMEOUT).build())
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .requestQueueSize(MAX_PENDING_COMMANDS)
                .build()
    }

    fun orderBook(market: String): PublicOrderBookQueryResult =
        read(key(market, "book"), PublicOrderBookQueryResult::class.java, ::PublicOrderBookQueryResult) { book ->
            if (book.code in SOURCE_STATUS_CODES) return@read true
            book.code == OrderQueryCode.ORDER_BOOK_FOUND &&
                book.marketId == market &&
                (book.asOfMatchingResultSequence ?: -1) >= 0 &&
                book.bids != null && book.asks != null
        }

    fun latestTrade(market: String): LatestSettledTradeQueryResult =
        read(key(market, "ticker"), LatestSettledTradeQueryResult::class.java, ::LatestSettledTradeQueryResult) { result ->
            if (result.code in SOURCE_STATUS_CODES) return@read true
            if (result.marketId != market || (result.asOfSettlementResultSequence ?: -1) < 0) return@read false
            when (result.code) {
                OrderQueryCode.LATEST_SETTLED_TRADE -> result.trade != null
                OrderQueryCode.NO_SETTLED_TRADE_AS_OF -> result.trade == null
                else -> false
            }
        }

    fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow {
        require(count in 1..CANDLE_HISTORY_COUNT)
        val window =
            read(
                candlesKey(market, interval),
                CandleQueryWindow::class.java,
                { statusWindow(interval, count, it) },
            ) { value ->
                validCandleWindow(market, interval, value)
            }
        if (window.result.code != OrderQueryCode.CANDLES_FOUND || count == CANDLE_HISTORY_COUNT) return window

        val from = interval.shift(window.to, -count.toLong())
        val candles = checkNotNull(window.result.candles).dropWhile { it.startedAt < from }
        return window.copy(from = from, result = window.result.copy(candles = candles))
    }

    private fun validCandleWindow(
        market: String,
        interval: CandleInterval,
        window: CandleQueryWindow,
    ): Boolean {
        val validRange =
            try {
                window.to == interval.start(window.to) &&
                    window.from == interval.shift(window.to, -CANDLE_HISTORY_COUNT.toLong())
            } catch (_: DateTimeException) {
                false
            }
        if (!validRange) return false

        val result = window.result
        if (result.from != null || result.to != null ||
            (result.marketId != null && result.marketId != market) ||
            (result.interval != null && result.interval != interval.code)
        ) {
            return false
        }
        val projected = result.asOfSettlementResultSequence
        val source = result.sourceSettlementResultSequence
        val hasIdentity = result.marketId == market && result.interval == interval.code
        val validProgress = hasIdentity && projected != null && projected >= 0 && source != null && source >= projected
        if (result.code in SOURCE_STATUS_CODES) {
            val withoutProgress = result.code != OrderQueryCode.QUERY_CATCHING_UP && projected == null && source == null
            return result.candles == null && (withoutProgress || validProgress)
        }

        val candles: List<Candle?> = result.candles ?: return false
        if (result.code != OrderQueryCode.CANDLES_FOUND || !validProgress || candles.size > CANDLE_HISTORY_COUNT) {
            return false
        }

        var previousStart: Instant? = null
        for (candle in candles) {
            if (candle == null) return false
            val start = candle.startedAt
            if (start < window.from || start >= window.to || start != interval.start(start) ||
                (previousStart != null && start <= previousStart)
            ) {
                return false
            }
            if (candle.low <= 0 || candle.open !in candle.low..candle.high || candle.close !in candle.low..candle.high ||
                candle.volume.length !in 1..38 || candle.volume.first() !in '1'..'9' || candle.volume.any { it !in '0'..'9' }
            ) {
                return false
            }
            previousStart = start
        }
        return true
    }

    fun writeBook(
        market: String,
        book: PublicOrderBookQueryResult,
        observedAtMillis: Long,
    ) = write(key(market, "book"), book, observedAtMillis)

    fun writeLatestTrade(
        market: String,
        trade: LatestSettledTradeQueryResult,
        observedAtMillis: Long,
    ) = write(key(market, "ticker"), trade, observedAtMillis)

    fun writeCandles(
        market: String,
        interval: CandleInterval,
        window: CandleQueryWindow,
        observedAtMillis: Long,
    ) = write(candlesKey(market, interval), window, observedAtMillis)

    private fun key(
        market: String,
        channel: String,
    ) = "$prefix:$market:$channel"

    private fun candlesKey(
        market: String,
        interval: CandleInterval,
    ) = key(market, "candles:v2:${interval.code}")

    private fun <T : Any> read(
        key: String,
        type: Class<T>,
        status: (OrderQueryCode) -> T,
        valid: (T) -> Boolean,
    ): T =
        try {
            val value = commands().get(key)
            if (value == null) {
                status(OrderQueryCode.QUERY_NOT_READY)
            } else {
                val decoded: T? = json.readValue(value, type)
                if (decoded != null && valid(decoded)) decoded else status(OrderQueryCode.QUERY_INCONSISTENT)
            }
        } catch (error: RedisException) {
            val code =
                if (error is RedisCommandExecutionException && error.message?.startsWith("WRONGTYPE ") == true) {
                    OrderQueryCode.QUERY_INCONSISTENT
                } else {
                    OrderQueryCode.QUERY_UNAVAILABLE
                }
            status(code)
        } catch (_: JacksonException) {
            status(OrderQueryCode.QUERY_INCONSISTENT)
        }

    private fun write(
        key: String,
        value: Any,
        observedAtMillis: Long,
    ) {
        val expiresAtMillis = observedAtMillis + CACHE_TTL_MS
        if (expiresAtMillis <= System.currentTimeMillis()) return
        // Redis가 지연된 쓰기를 실행해도 기존 시세의 유효기간은 연장하지 않는다.
        commands().set(key, json.writeValueAsString(value), SetArgs().pxAt(expiresAtMillis))
    }

    private fun commands(): RedisCommands<String, String> {
        connection?.let { return it.sync() }
        val acquired =
            try {
                lock.tryLock(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RedisConnectionException("공개 시세 Redis 연결이 중단됐습니다", error)
            }
        if (!acquired) throw RedisConnectionException("공개 시세 Redis 연결 시간이 초과됐습니다")
        try {
            if (closed) throw RedisConnectionException("공개 시세 Redis가 종료됐습니다")
            return (connection ?: client.connect().also { connection = it }).sync()
        } finally {
            lock.unlock()
        }
    }

    override fun close() {
        lock.withLock {
            closed = true
            connection?.close()
            connection = null
            client.shutdown()
        }
    }

    companion object {
        const val CANDLE_HISTORY_COUNT = 200
        private const val CACHE_TTL_MS = 3_000L
        private const val MAX_PENDING_COMMANDS = 64
        private val COMMAND_TIMEOUT = Duration.ofMillis(250)
        private val SOURCE_STATUS_CODES =
            setOf(
                OrderQueryCode.QUERY_NOT_READY,
                OrderQueryCode.QUERY_CATCHING_UP,
                OrderQueryCode.QUERY_UNAVAILABLE,
                OrderQueryCode.QUERY_INCONSISTENT,
            )

        fun statusWindow(
            interval: CandleInterval,
            count: Int,
            code: OrderQueryCode,
        ): CandleQueryWindow {
            val to = interval.shift(interval.start(Instant.now()), 1)
            return CandleQueryWindow(interval.shift(to, -count.toLong()), to, CandleQueryResult(code))
        }
    }
}
