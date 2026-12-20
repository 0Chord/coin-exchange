package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.marketdata.application.AppliedMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.marketdata.application.port.PublicMarketDataReader
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.marketdata.candle.CandleInterval
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.ClusterLineage
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SetArgs
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

/** 확정된 시세의 최신 전체값만 보관한다. 연결은 첫 읽기 또는 쓰기에 연다. */
class RedisMarketDataCache(
    url: String,
    lineage: ClusterLineage,
    private val json: JsonMapper,
    legacyMarkets: Set<String>? = null,
) : PublicMarketDataReader,
    AutoCloseable {
    constructor(url: String, namespace: OrderQueryNamespace, json: JsonMapper) :
        this(url, namespace.fundsLineage, json, namespace.markets)

    private val connection = RedisMarketConnection(url)
    private val keys = MarketDataKeys(lineage)
    private val catalog = RedisMarketCatalog(connection, keys, json, legacyMarkets)

    override fun catalog(): PublicMarketCatalogRead = catalog.catalog()

    fun publishCatalog(catalog: PublicMarketCatalog): Boolean = this.catalog.publishCatalog(catalog)

    fun hasVerifiedPublication(catalog: PublicMarketCatalog): Boolean = this.catalog.hasVerifiedPublication(catalog)

    fun hasVerifiedPolicy(
        release: TradingPolicyRelease,
        configuration: PublicMarketCatalog,
    ): Boolean = hasVerifiedPublication(AppliedMarketCatalog.from(configuration, release))

    fun publishPolicy(
        release: TradingPolicyRelease,
        source: PublicMarketCatalogSource,
        previousHash: String? = null,
    ): String {
        val configuration = checkNotNull(source.read()) { "market configuration not ready" }
        check(release.configurationVersion.toString() == configuration.configurationVersion)
        val candidate = if (release.version == 0L) configuration else AppliedMarketCatalog.from(configuration, release)
        val hash = candidate.publicHash ?: AppliedMarketCatalog.fingerprint(configuration.configurationVersion, "0", configuration.markets)
        check(previousHash == null || previousHash == hash) { "previously published policy fingerprint differs" }
        var published = false
        source.publishIfCurrent(configuration) { published = publishCatalog(candidate) }
        check(published) { "market policy publication was not confirmed" }
        return hash
    }

    override fun marketAccess(market: String): PublicMarketAccess = catalog.marketAccess(market)

    override fun orderBook(market: String): PublicOrderBookQueryResult =
        readMarket(market, "book", PublicOrderBookQueryResult::class.java, ::PublicOrderBookQueryResult) { book ->
            MarketSnapshotValidator.validBook(market, book)
        }

    override fun latestTrade(market: String): LatestSettledTradeQueryResult =
        readMarket(market, "ticker", LatestSettledTradeQueryResult::class.java, ::LatestSettledTradeQueryResult) { result ->
            MarketSnapshotValidator.validTrade(market, result)
        }

    override fun candles(
        market: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow {
        require(count in 1..CANDLE_HISTORY_COUNT)
        val window =
            readMarket(
                market,
                keys.candlesChannel(interval),
                CandleQueryWindow::class.java,
                { statusWindow(interval, count, it) },
            ) { value ->
                MarketSnapshotValidator.validCandleWindow(market, interval, value)
            }
        if (window.result.code != OrderQueryCode.CANDLES_FOUND || count == CANDLE_HISTORY_COUNT) return window

        val from = interval.shift(window.to, -count.toLong())
        val candles = checkNotNull(window.result.candles).dropWhile { it.startedAt < from }
        return window.copy(from = from, result = window.result.copy(candles = candles))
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
        sequence = book.asOfMatchingResultSequence.takeIf { book.code == OrderQueryCode.ORDER_BOOK_FOUND },
        verified = version != null && MarketSnapshotValidator.validBook(market, book),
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
        sequence =
            trade.asOfSettlementResultSequence.takeIf {
                trade.code == OrderQueryCode.LATEST_SETTLED_TRADE || trade.code == OrderQueryCode.NO_SETTLED_TRADE_AS_OF
            },
        verified = version != null && MarketSnapshotValidator.validTrade(market, trade),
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
            keys.candlesChannel(interval),
            window,
            observedAtMillis,
            version,
            sequence = result.asOfSettlementResultSequence.takeIf { ready },
            verified = version != null && ready && MarketSnapshotValidator.validCandleWindow(market, interval, window),
            sourceSequence = result.sourceSettlementResultSequence.takeIf { ready },
        )
    }

    private fun <T : Any> readMarket(
        market: String,
        channel: String,
        type: Class<T>,
        status: (OrderQueryCode) -> T,
        valid: (T) -> Boolean,
    ): T =
        MarketDataRead.read(status) {
            val publication = catalog.readPublication(market, channel)
            require(publication.access != PublicMarketAccess.UNKNOWN) { "unsupported query market" }
            val encoded = publication.encoded ?: return@read status(OrderQueryCode.QUERY_NOT_READY)
            val decoded: T? = json.readValue(encoded, type)
            if (decoded != null && valid(decoded)) decoded else status(OrderQueryCode.QUERY_INCONSISTENT)
        }

    /** Redis 처리가 늦어져도 시세의 유효 기간은 늘어나지 않는다. */
    private fun write(
        market: String,
        channel: String,
        value: Any,
        observedAtMillis: Long,
        version: String?,
        sequence: Long?,
        verified: Boolean,
        sourceSequence: Long? = null,
    ) {
        val expiresAtMillis = observedAtMillis + CACHE_TTL_MS
        if (expiresAtMillis <= System.currentTimeMillis()) return
        val key = keys.key(market, channel, version)
        val encoded = json.writeValueAsString(value)
        if (version == null) {
            connection.commands().set(key, encoded, SetArgs().pxAt(expiresAtMillis))
        } else {
            connection.commands().eval<Long>(
                MarketDataScripts.WRITE_NEWER_SNAPSHOT,
                ScriptOutputType.INTEGER,
                arrayOf(key, keys.progress(version)),
                encoded,
                expiresAtMillis.toString(),
                sequence?.toString().orEmpty(),
                sourceSequence?.toString().orEmpty(),
                if (verified) "1" else "0",
            )
        }
    }

    override fun close() = connection.close()

    companion object {
        const val CANDLE_HISTORY_COUNT = 200
        private const val CACHE_TTL_MS = 3_000L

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
