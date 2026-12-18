package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandlePublicationProgress
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.port.CandlePublicationProgressReader
import com.exchange.core.marketdata.candle.CandleInterval
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 기존 읽기 원본을 한 곳에서 확인하고 커밋된 최신값을 Redis에 교체한다. */
class RedisMarketDataCacheWorker(
    private val markets: Set<String>,
    private val cache: RedisMarketDataCache,
    private val orderQuery: OrderQueryUseCase,
    private val candles: CandleQueryUseCase,
    private val projection: CandlePublicationProgressReader,
    private val catalogSource: PublicMarketCatalogSource?,
    private val publishStaticCatalog: Boolean = true,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val books = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("redis-market-books").factory())
    private val settled = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("redis-market-settled").factory())
    private val windows = mutableMapOf<Pair<String, CandleInterval>, CandleQueryWindow>()

    @Volatile
    private var publishingCatalog: PublicMarketCatalog? = null

    @Volatile
    private var previousCatalog: PublicMarketCatalog? = null

    fun start() {
        publishEvery(books, 100, ::publishBooks)
        publishEvery(settled, 500, ::publishSettled)
    }

    private fun publishBooks() {
        val catalog = publishingCatalog
        if (catalogSource != null && catalog == null) return
        val activeMarkets = catalog?.markets?.map { it.marketId } ?: markets
        for (market in activeMarkets) {
            val observedAtMillis = System.currentTimeMillis()
            val book = orderQuery.getOrderBook(market)
            writeSnapshots(catalog, market) { cache.writeBook(market, book, observedAtMillis, it) }
        }
    }

    private inline fun writeSnapshots(
        catalog: PublicMarketCatalog?,
        market: String,
        write: (String?) -> Unit,
    ) {
        val previous = previousCatalog
        write(catalog?.configurationVersion)
        if (previous != null && previous.configurationVersion != catalog?.configurationVersion &&
            previous.contains(market)
        ) {
            write(previous.configurationVersion)
        }
    }

    private fun publishSettled() {
        val verifiedCatalog = available { catalogSource?.read() }
        val previous = publishingCatalog
        if (verifiedCatalog != null && (previous == null || newer(verifiedCatalog, previous))) {
            windows.clear()
            previousCatalog = servedPredecessor()
            publishingCatalog = verifiedCatalog
        } else if (previousCatalog != null && verifiedCatalog != null) {
            previousCatalog = servedPredecessor()
        }
        val catalog = publishingCatalog
        if (catalogSource != null && catalog == null) return
        val activeMarkets = catalog?.markets?.map { it.marketId } ?: markets
        for (market in activeMarkets) {
            val tradeObservedAtMillis = System.currentTimeMillis()
            val latestTrade = available { orderQuery.getLatestSettledTrade(market) }
            val trade = latestTrade ?: LatestSettledTradeQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
            writeSnapshots(catalog, market) { cache.writeLatestTrade(market, trade, tradeObservedAtMillis, it) }

            val candlesObservedAtMillis = System.currentTimeMillis()
            val progress = available { projection.publicationProgress(market) }
            for (interval in CandleInterval.entries) {
                val window = window(market, interval, progress)
                writeSnapshots(catalog, market) { cache.writeCandles(market, interval, window, candlesObservedAtMillis, it) }
            }
        }
        if (publishStaticCatalog && verifiedCatalog != null && verifiedCatalog == catalog) publishCatalog(verifiedCatalog)
    }

    private fun servedPredecessor(): PublicMarketCatalog? {
        if (publishStaticCatalog) return null
        return when (val current = cache.catalog()) {
            is PublicMarketCatalogRead.Ready -> current.catalog.takeIf { catalogSource?.supportsPrevious(it) == true }
            is PublicMarketCatalogRead.Unavailable -> previousCatalog
        }
    }

    /** 새 목록을 공개할 때만 원본의 잠금을 잡아 적용 위치를 대조한다. */
    private fun publishCatalog(catalog: PublicMarketCatalog) {
        when (val current = cache.catalog()) {
            is PublicMarketCatalogRead.Ready -> if (!newer(catalog, current.catalog)) return
            is PublicMarketCatalogRead.Unavailable -> if (current.code == OrderQueryCode.QUERY_UNAVAILABLE) return
        }
        catalogSource?.publishIfCurrent(catalog) { cache.publishCatalog(catalog) }
    }

    private fun newer(
        observed: PublicMarketCatalog,
        previous: PublicMarketCatalog,
    ): Boolean = observed.configurationVersion.toLong() > previous.configurationVersion.toLong()

    private fun window(
        market: String,
        interval: CandleInterval,
        progress: CandlePublicationProgress?,
    ): CandleQueryWindow {
        val key = market to interval
        if (progress == null || progress.code != OrderQueryCode.CANDLES_FOUND) {
            windows.remove(key)
            val code = progress?.code ?: OrderQueryCode.QUERY_UNAVAILABLE
            val status = RedisMarketDataCache.statusWindow(interval, RedisMarketDataCache.CANDLE_HISTORY_COUNT, code)
            if (progress?.sourceThrough == null) return status
            return status.copy(
                result =
                    status.result.copy(
                        marketId = market,
                        interval = interval.code,
                        asOfSettlementResultSequence = progress.projectedThrough ?: 0L,
                        sourceSettlementResultSequence = progress.sourceThrough,
                    ),
            )
        }

        val previous = windows[key]
        val to = interval.shift(interval.start(Instant.now()), 1)
        if (previous != null && previous.to == to &&
            previous.result.asOfSettlementResultSequence == progress.projectedThrough &&
            previous.result.sourceSettlementResultSequence == progress.sourceThrough
        ) {
            return previous
        }

        val read = available { candles.get(market, interval, RedisMarketDataCache.CANDLE_HISTORY_COUNT) }
        if (read != null && read.result.code == OrderQueryCode.CANDLES_FOUND) {
            windows[key] = read
        } else {
            windows.remove(key)
        }
        return read
            ?: RedisMarketDataCache.statusWindow(interval, RedisMarketDataCache.CANDLE_HISTORY_COUNT, OrderQueryCode.QUERY_UNAVAILABLE)
    }

    private fun <T> available(read: () -> T): T? =
        try {
            read()
        } catch (_: DataAccessException) {
            null
        } catch (_: TransactionException) {
            null
        }

    private fun publishEvery(
        executor: ScheduledExecutorService,
        delayMs: Long,
        publish: () -> Unit,
    ) {
        var failed = false
        executor.scheduleWithFixedDelay({
            try {
                publish()
                failed = false
            } catch (error: RuntimeException) {
                if (!failed && !executor.isShutdown) logger.warn("Redis 시세 갱신에 실패했습니다", error)
                failed = true
            }
        }, 0, delayMs, TimeUnit.MILLISECONDS)
    }

    override fun close() {
        books.shutdownNow()
        settled.shutdownNow()
    }
}
