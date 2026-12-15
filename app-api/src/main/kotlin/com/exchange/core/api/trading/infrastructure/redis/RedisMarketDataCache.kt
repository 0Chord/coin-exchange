package com.exchange.core.api.trading.infrastructure.redis

import com.exchange.core.api.trading.application.Candle
import com.exchange.core.api.trading.application.CandleInterval
import com.exchange.core.api.trading.application.CandleQueryResult
import com.exchange.core.api.trading.application.CandleQueryWindow
import com.exchange.core.api.trading.application.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.OrderQueryCode
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.PublicMarketAccess
import com.exchange.core.api.trading.application.PublicMarketCatalog
import com.exchange.core.api.trading.application.PublicMarketCatalogRead
import com.exchange.core.api.trading.application.PublicOrderBookQueryResult
import com.exchange.core.trading.request.topology.ClusterLineage
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisConnectionException
import io.lettuce.core.RedisException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SetArgs
import io.lettuce.core.SocketOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.sync.RedisCommands
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.type.LogicalType
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 확정된 시세의 최신 전체값만 보관한다. 연결은 첫 읽기 또는 쓰기에 연다. */
internal class RedisMarketDataCache(
    url: String,
    lineage: ClusterLineage,
    private val json: JsonMapper,
    private val legacyMarkets: Set<String>? = null,
) : AutoCloseable {
    constructor(url: String, namespace: OrderQueryNamespace, json: JsonMapper) :
        this(url, namespace.fundsLineage, json, namespace.markets)

    private val prefix = "exchange:market-data:v1:${lineage.high}:${lineage.low}"
    private val catalogKey = "$prefix:active-catalog"
    private val legacyProbeKeys = legacyMarkets.orEmpty().flatMap { listOf(key(it, "book", null), key(it, "ticker", null)) }
    private val client = RedisClient.create(RedisURI.create(url).apply { timeout = COMMAND_TIMEOUT })
    private val lock = ReentrantLock()
    private val catalogReader =
        json
            .rebuild()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
            ).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual) { config ->
                listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)
                    .forEach { config.setCoercion(it, CoercionAction.Fail) }
            }.build()
            .readerFor(PublicMarketCatalog::class.java)

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    @Volatile
    private var catalogObserved = false

    @Volatile
    private var legacyObserved = false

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

    fun catalog(): PublicMarketCatalogRead =
        readRedis({ PublicMarketCatalogRead.Unavailable(it) }) {
            val encoded = commands().get(catalogKey)
            if (encoded == null) {
                PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_NOT_READY)
            } else {
                PublicMarketCatalogRead.Ready(decodeCatalog(encoded))
            }
        }

    fun marketAccess(market: String): PublicMarketAccess =
        readRedis({ PublicMarketAccess.CATALOG_UNAVAILABLE }) { readPublication(market, channel = null).access }

    fun orderBook(market: String): PublicOrderBookQueryResult =
        readMarket(market, "book", PublicOrderBookQueryResult::class.java, ::PublicOrderBookQueryResult) { book ->
            if (book.code in SOURCE_STATUS_CODES) return@readMarket true
            book.code == OrderQueryCode.ORDER_BOOK_FOUND &&
                book.marketId == market &&
                (book.asOfMatchingResultSequence ?: -1) >= 0 &&
                book.bids != null && book.asks != null
        }

    fun latestTrade(market: String): LatestSettledTradeQueryResult =
        readMarket(market, "ticker", LatestSettledTradeQueryResult::class.java, ::LatestSettledTradeQueryResult) { result ->
            if (result.code in SOURCE_STATUS_CODES) return@readMarket true
            if (result.marketId != market || (result.asOfSettlementResultSequence ?: -1) < 0) return@readMarket false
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
            readMarket(
                market,
                candlesChannel(interval),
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
        version: String? = null,
    ) = write(
        market,
        "book",
        book,
        observedAtMillis,
        version,
        book.asOfMatchingResultSequence.takeIf {
            book.code ==
                OrderQueryCode.ORDER_BOOK_FOUND
        },
    )

    fun writeLatestTrade(
        market: String,
        trade: LatestSettledTradeQueryResult,
        observedAtMillis: Long,
        version: String? = null,
    ) = write(
        market,
        "ticker",
        trade,
        observedAtMillis,
        version,
        trade.asOfSettlementResultSequence.takeIf {
            trade.code == OrderQueryCode.LATEST_SETTLED_TRADE ||
                trade.code == OrderQueryCode.NO_SETTLED_TRADE_AS_OF
        },
    )

    fun writeCandles(
        market: String,
        interval: CandleInterval,
        window: CandleQueryWindow,
        observedAtMillis: Long,
        version: String? = null,
    ) {
        val result = window.result
        val ready = result.code == OrderQueryCode.CANDLES_FOUND
        write(
            market,
            candlesChannel(interval),
            window,
            observedAtMillis,
            version,
            sequence = result.asOfSettlementResultSequence.takeIf { ready },
            sourceSequence = result.sourceSettlementResultSequence.takeIf { ready },
        )
    }

    fun publishCatalog(catalog: PublicMarketCatalog): Boolean {
        val version = catalog.configurationVersion
        val keys =
            buildList {
                add(catalogKey)
                for (market in catalog.markets) {
                    add(key(market.marketId, "book", version))
                    add(key(market.marketId, "ticker", version))
                    for (interval in CandleInterval.entries) add(key(market.marketId, candlesChannel(interval), version))
                }
            }
        val commands = commands()
        val current = readRedis({ null }) { commands.get(catalogKey) }
        val damaged =
            current?.takeIf { encoded ->
                readRedis({ true }) {
                    decodeCatalog(encoded)
                    false
                }
            }
        val (seconds, micros) = commands.time()
        val redisDeadline = seconds.toLong() * 1_000 + micros.toLong() / 1_000 + PUBLICATION_VALID_MS
        val lockDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PUBLICATION_VALID_MS)
        try {
            val published: Long =
                commands.eval(
                    PUBLISH_CATALOG,
                    ScriptOutputType.INTEGER,
                    keys.toTypedArray(),
                    version,
                    json.writeValueAsString(catalog),
                    redisDeadline.toString(),
                    damaged.orEmpty(),
                )
            return published == 1L
        } catch (error: RedisException) {
            // Redis 응답을 놓쳐도 명령의 유효 시간이 끝나기 전에 원본 잠금을 반환하지 않는다.
            waitForPublicationExpiry(lockDeadline)
            throw error
        }
    }

    private fun waitForPublicationExpiry(deadlineNanos: Long) {
        var interrupted = Thread.interrupted()
        var remaining = deadlineNanos - System.nanoTime()
        while (remaining > 0) {
            LockSupport.parkNanos(remaining)
            interrupted = Thread.interrupted() || interrupted
            remaining = deadlineNanos - System.nanoTime()
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun key(
        market: String,
        channel: String,
        version: String?,
    ) = if (version == null) "$prefix:$market:$channel" else "$prefix:generation:$version:$market:$channel"

    private fun candlesChannel(interval: CandleInterval) = "candles:v2:${interval.code}"

    private fun <T : Any> readMarket(
        market: String,
        channel: String,
        type: Class<T>,
        status: (OrderQueryCode) -> T,
        valid: (T) -> Boolean,
    ): T =
        readRedis(status) {
            val publication = readPublication(market, channel)
            require(publication.access != PublicMarketAccess.UNKNOWN) { "unsupported query market" }
            val encoded = publication.encoded ?: return@readRedis status(OrderQueryCode.QUERY_NOT_READY)
            val decoded: T? = json.readValue(encoded, type)
            if (decoded != null && valid(decoded)) decoded else status(OrderQueryCode.QUERY_INCONSISTENT)
        }

    private fun readPublication(
        market: String,
        channel: String?,
    ): MarketPublication {
        val legacyAllowed = legacyMarkets != null && !catalogObserved
        val confirmedLegacy = legacyAllowed && legacyObserved
        val probes = if (legacyAllowed && !confirmedLegacy) legacyProbeKeys else emptyList()
        val legacyFrame = if (channel == null) catalogKey else key(market, channel, null)
        val values: List<String?> =
            commands().eval(
                READ_MARKET,
                ScriptOutputType.MULTI,
                (listOf(catalogKey, legacyFrame) + probes).toTypedArray(),
                "$prefix:generation:",
                if (channel == null) "" else ":$market:$channel",
                if (confirmedLegacy) "1" else "0",
            )
        val catalog = values[0]
        if (catalog != null) {
            val access = if (decodeCatalog(catalog).contains(market)) PublicMarketAccess.ACTIVE else PublicMarketAccess.UNKNOWN
            return MarketPublication(access, values[1])
        }
        if (values[2] == "1" && !catalogObserved) {
            legacyObserved = true
            val access = if (market in legacyMarkets.orEmpty()) PublicMarketAccess.ACTIVE else PublicMarketAccess.UNKNOWN
            return MarketPublication(access, values[1])
        }
        return MarketPublication(PublicMarketAccess.CATALOG_UNAVAILABLE, encoded = null)
    }

    private data class MarketPublication(
        val access: PublicMarketAccess,
        val encoded: String?,
    )

    private fun decodeCatalog(encoded: String): PublicMarketCatalog {
        catalogObserved = true
        return catalogReader.readValue<PublicMarketCatalog?>(encoded)
            ?: throw InvalidMarketCatalogException()
    }

    private fun <R> readRedis(
        status: (OrderQueryCode) -> R,
        read: () -> R,
    ): R =
        try {
            read()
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
        } catch (_: InvalidMarketCatalogException) {
            status(OrderQueryCode.QUERY_INCONSISTENT)
        }

    private fun write(
        market: String,
        channel: String,
        value: Any,
        observedAtMillis: Long,
        version: String?,
        sequence: Long?,
        sourceSequence: Long? = null,
    ) {
        val expiresAtMillis = observedAtMillis + CACHE_TTL_MS
        if (expiresAtMillis <= System.currentTimeMillis()) return
        // Redis가 지연된 쓰기를 실행해도 기존 시세의 유효기간은 연장하지 않는다.
        val key = key(market, channel, version)
        val encoded = json.writeValueAsString(value)
        if (version == null) {
            commands().set(key, encoded, SetArgs().pxAt(expiresAtMillis))
        } else {
            commands().eval<Long>(
                WRITE_NEWER_SNAPSHOT,
                ScriptOutputType.INTEGER,
                arrayOf(key, "$prefix:generation:$version:progress"),
                encoded,
                expiresAtMillis.toString(),
                sequence?.toString().orEmpty(),
                sourceSequence?.toString().orEmpty(),
            )
        }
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

    private class InvalidMarketCatalogException : RuntimeException()

    companion object {
        const val CANDLE_HISTORY_COUNT = 200
        private const val CACHE_TTL_MS = 3_000L
        private const val PUBLICATION_VALID_MS = 200L
        private const val MAX_PENDING_COMMANDS = 64
        private val COMMAND_TIMEOUT = Duration.ofMillis(250)
        private val SOURCE_STATUS_CODES =
            setOf(
                OrderQueryCode.QUERY_NOT_READY,
                OrderQueryCode.QUERY_CATCHING_UP,
                OrderQueryCode.QUERY_UNAVAILABLE,
                OrderQueryCode.QUERY_INCONSISTENT,
            )

        private val READ_MARKET =
            """
            local raw = redis.call('GET', KEYS[1])
            local wantFrame = ARGV[2] ~= ''
            if not raw then
                if ARGV[3] == '1' or (#KEYS > 2 and redis.call('EXISTS', unpack(KEYS, 3)) > 0) then
                    local frame = wantFrame and redis.call('GET', KEYS[2])
                    return {false, frame, '1'}
                end
                return {false, false, false}
            end
            if not wantFrame then return {raw, false, false} end
            local decoded, catalog = pcall(cjson.decode, raw)
            if not decoded or type(catalog) ~= 'table' then return {raw, false, false} end
            local version = catalog.configurationVersion
            if type(version) ~= 'string' or not string.match(version, '^[1-9][0-9]*$') then return {raw, false, false} end
            local frame = redis.call('GET', ARGV[1] .. version .. ARGV[2])
            return {raw, frame, false}
            """.trimIndent()

        // Lua 숫자만으로 64비트 구성 버전을 모두 정확히 비교할 수 없다.
        private val PUBLISH_CATALOG =
            """
            local now = redis.call('TIME')
            if tonumber(ARGV[3]) <= tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) then return 0 end
            local current = redis.pcall('GET', KEYS[1])
            if current == ARGV[2] then return 1 end
            if type(current) == 'string' then
                local decoded, catalog = pcall(cjson.decode, current)
                if decoded and type(catalog) == 'table' then
                    local version = catalog.configurationVersion
                    if type(version) == 'string' then
                        if #version > #ARGV[1] or (#version == #ARGV[1] and version > ARGV[1]) then return 0 end
                        if version == ARGV[1] and current ~= ARGV[4] then return 0 end
                    end
                end
            end
            for i = 2, #KEYS do
                local value = redis.call('GET', KEYS[i])
                if not value then return 0 end
                local decoded, frame = pcall(cjson.decode, value)
                if not decoded or type(frame) ~= 'table' then return 0 end
                local key = KEYS[i]
                if string.sub(key, -5) == ':book' then
                    if frame.code ~= 'ORDER_BOOK_FOUND' then return 0 end
                elseif string.sub(key, -7) == ':ticker' then
                    if frame.code ~= 'LATEST_SETTLED_TRADE' and frame.code ~= 'NO_SETTLED_TRADE_AS_OF' then return 0 end
                elseif type(frame.result) ~= 'table' or frame.result.code ~= 'CANDLES_FOUND' then
                    return 0
                end
            end
            redis.call('SET', KEYS[1], ARGV[2])
            return 1
            """.trimIndent()

        private val WRITE_NEWER_SNAPSHOT =
            """
            local function lower(next, previous)
                return #next < #previous or (#next == #previous and next < previous)
            end
            local expires = tonumber(ARGV[2])
            local now = redis.call('TIME')
            if expires <= tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000) then return 0 end
            if redis.call('PEXPIRETIME', KEYS[1]) > expires then return 0 end
            local sequence = ARGV[3]
            local source = ARGV[4]
            if sequence ~= '' then
                local previous = redis.call('HGET', KEYS[2], KEYS[1])
                if previous then
                    local priorSequence, priorSource = string.match(previous, '^([0-9]+):([0-9]*)$')
                    if not priorSequence or lower(sequence, priorSequence) or lower(source, priorSource) then return 0 end
                end
                redis.call('HSET', KEYS[2], KEYS[1], sequence .. ':' .. source)
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PXAT', ARGV[2])
            return 1
            """.trimIndent()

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
