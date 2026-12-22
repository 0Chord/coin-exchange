package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.marketdata.application.model.PublicMarket
import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.marketdata.application.model.PublicOrderRules
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.marketdata.book.PublicOrderBookLevel
import com.exchange.core.marketdata.candle.CandleInterval
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyAsset
import com.exchange.core.trading.policy.PolicyLimit
import com.exchange.core.trading.policy.PolicyMarket
import com.exchange.core.trading.policy.PolicyMarketStatus
import com.exchange.core.trading.policy.PolicyTier
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.ClusterLineage
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RedisPublicMarketCatalogTest {
    @Test
    fun `공개 원화 정책은 Redis 왕복 후에도 정수 문자열을 유지하고 변조된 구간과 한도는 공개하지 않는다`() {
        val bands = listOf(PriceTickBand(1, 1), PriceTickBand(1_000, 10), PriceTickBand(10_000, 100))
        assertCatalogRoundTrip(OrderRules.initial(AssetId("KRW"), 8, bands, 500_000_000_000L, 100_000_000_000_000_000L))
    }

    private fun assertCatalogRoundTrip(rules: OrderRules) {
        val definition = MarketDefinition(MarketId("PEPE-KRW"), AssetId("PEPE"), AssetId("KRW"), 0, rules = rules)
        val policy = requireNotNull(PublicOrderRules.from(definition))
        val market = PublicMarket("PEPE-KRW", "PEPE", "KRW", 0, 8, "1", "1", false, policy)
        val catalog = PublicMarketCatalog("1", listOf(market))
        val lineage = ClusterLineage(41, 42)
        val json = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
        CatalogRedis().use { redis ->
            redis.start()
            val url = "redis://${redis.host}:${redis.getMappedPort(6379)}"
            RedisMarketDataCache(url, lineage, json).use { cache ->
                publishEmptyMarket(cache, market.marketId, "1")
                assertTrue(cache.publishCatalog(catalog))
                assertEquals(PublicMarketCatalogRead.Ready(catalog), cache.catalog())
                val key = MarketDataKeys(lineage).catalogKey
                val raw = redis.execInContainer("redis-cli", "GET", key).stdout.trim()
                val changes =
                    listOf(
                        raw.replace(",\"orderRules\":" + json.writeValueAsString(policy), ""),
                        raw.replace("\"publicHash\":", "\"omitted\":"),
                        raw.replace("\"orderRules\":", "\"orderPolicy\":1,\"orderRules\":"),
                        raw.replace(json.writeValueAsString(policy), "null"),
                        raw.replace("\"500000000000\"", "\"500000000001\""),
                        raw.replace("\"100000000000000000\"", "100000000000000000"),
                        raw.replace("\"tick\":\"10\"", "\"tick\":\"11\""),
                        raw.replace(json.writeValueAsString(policy.priceBands.first()) + ",", ""),
                    )
                for (changed in changes) {
                    assertNotEquals(raw, changed)
                    assertEquals(0, redis.execInContainer("redis-cli", "SET", key, changed).exitCode)
                    assertEquals(PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_INCONSISTENT), cache.catalog())
                    assertEquals(PublicMarketAccess.CATALOG_UNAVAILABLE, cache.marketAccess(market.marketId))
                    publishEmptyMarket(cache, market.marketId, "1")
                    assertTrue(cache.publishCatalog(catalog))
                    assertEquals(PublicMarketCatalogRead.Ready(catalog), cache.catalog())
                }
            }
        }
    }

    @Test
    fun `새 마켓 시세가 저장 전이나 공개 직전에 손상되면 기존 목록을 유지한다`() {
        CatalogRedis().use { redis ->
            redis.start()
            val url = "redis://${redis.host}:${redis.getMappedPort(6379)}"
            val lineage = ClusterLineage(41, 42)
            val json = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
            val btc = PublicMarket("BTC-USDT", "BTC", "USDT", 8, 6, "100", "1000000", true)
            val previous = PublicMarketCatalog("1", listOf(btc))
            val next = PublicMarketCatalog("2", listOf(btc))
            val market = btc.marketId
            RedisMarketDataCache(url, lineage, json).use { cache ->
                publishEmptyMarket(cache, market, "1")
                assertTrue(cache.publishCatalog(previous))
                publishEmptyMarket(cache, market, "2", sequence = 1)
                val bids = listOf(PublicOrderBookLevel(-1, "1"))
                val brokenBook = PublicOrderBookQueryResult(OrderQueryCode.ORDER_BOOK_FOUND, market, 1, bids, emptyList())
                val key = MarketDataKeys(lineage).key(market, "book", "2")
                val raw = json.writeValueAsString(brokenBook)
                assertEquals(0, redis.execInContainer("redis-cli", "SET", key, raw, "PX", "3000").exitCode)
                assertFalse(cache.publishCatalog(next))
                assertEquals(PublicMarketCatalogRead.Ready(previous), cache.catalog())

                cache.writeBook(market, brokenBook, System.currentTimeMillis(), "2")
                assertFalse(cache.publishCatalog(next))
                publishEmptyMarket(cache, market, "2", sequence = 1)
                val wrongTicker = LatestSettledTradeQueryResult(OrderQueryCode.NO_SETTLED_TRADE_AS_OF, "SUI-KRW", 0)
                cache.writeLatestTrade(market, wrongTicker, System.currentTimeMillis(), "2")
                assertFalse(cache.publishCatalog(next))
                publishEmptyMarket(cache, market, "2", sequence = 1)
                val interval = CandleInterval.ONE_MINUTE
                val brokenWindow = candleWindow(market, interval, sequence = 2, source = 1)
                cache.writeCandles(market, interval, brokenWindow, System.currentTimeMillis(), "2")
                assertFalse(cache.publishCatalog(next))
                assertEquals(PublicMarketCatalogRead.Ready(previous), cache.catalog())
                publishEmptyMarket(cache, market, "2", sequence = 1)
                assertTrue(cache.publishCatalog(next))
                assertEquals(PublicMarketCatalogRead.Ready(next), cache.catalog())
            }
        }
    }

    @Test
    fun `활성 목록은 준비된 같은 버전의 시세만 열고 이전 버전으로 돌아가지 않는다`() {
        CatalogRedis().use { redis ->
            redis.start()
            val url = "redis://${redis.host}:${redis.getMappedPort(6379)}"
            val lineage = ClusterLineage(41, 42)
            val json = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
            val legacy = { RedisMarketDataCache(url, lineage, json, setOf("BTC-USDT")) }
            RedisMarketDataCache(url, lineage, json).use { publisher ->
                RedisMarketDataCache(url, lineage, json).use { reader ->
                    legacy().use { legacyReader ->
                        verifyPublicCatalog(redis, publisher, reader, legacyReader, legacy)
                    }
                }
            }
        }
    }

    private fun verifyPublicCatalog(
        redis: GenericContainer<*>,
        publisher: RedisMarketDataCache,
        reader: RedisMarketDataCache,
        legacyReader: RedisMarketDataCache,
        newLegacyReader: () -> RedisMarketDataCache,
    ) {
        val btc = PublicMarket("BTC-USDT", "BTC", "USDT", 8, 6, "100", "1000000", true)
        val sui = PublicMarket("SUI-KRW", "SUI", "KRW", 9, 0, "1000", "1000000", false)
        val previous = PublicMarketCatalog("9223372036854775806", listOf(btc))
        val next = PublicMarketCatalog("9223372036854775807", listOf(btc, sui))
        val notReady = PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_NOT_READY)
        assertEquals(notReady, reader.catalog())
        assertEquals(OrderQueryCode.QUERY_NOT_READY, reader.orderBook(btc.marketId).code)
        assertEquals(PublicMarketAccess.CATALOG_UNAVAILABLE, legacyReader.marketAccess(btc.marketId))
        val legacyBook = PublicOrderBookQueryResult(OrderQueryCode.ORDER_BOOK_FOUND, btc.marketId, 2L, emptyList(), emptyList())
        publisher.writeBook(btc.marketId, legacyBook, System.currentTimeMillis())
        assertEquals(PublicMarketAccess.ACTIVE, legacyReader.marketAccess(btc.marketId))
        assertEquals(legacyBook, legacyReader.orderBook(btc.marketId))

        assertFalse(publisher.publishCatalog(previous))
        publishEmptyMarket(publisher, btc.marketId, previous.configurationVersion, sequence = 11L)
        assertTrue(publisher.publishCatalog(previous))
        assertEquals(PublicMarketCatalogRead.Ready(previous), reader.catalog())
        assertFailsWith<IllegalArgumentException> { reader.orderBook(sui.marketId) }

        publishEmptyMarket(publisher, btc.marketId, next.configurationVersion, sequence = 12L)
        assertFalse(publisher.publishCatalog(next))
        assertEquals(11L, reader.orderBook(btc.marketId).asOfMatchingResultSequence)
        publishEmptyMarket(publisher, sui.marketId, next.configurationVersion)
        assertTrue(publisher.publishCatalog(next))
        assertEquals(PublicMarketCatalogRead.Ready(next), reader.catalog())
        assertEquals(12L, reader.orderBook(btc.marketId).asOfMatchingResultSequence)
        val emptyBook = reader.orderBook(sui.marketId)
        assertEquals(OrderQueryCode.ORDER_BOOK_FOUND, emptyBook.code)
        assertEquals(PublicMarketCatalogRead.Ready(next), legacyReader.catalog())
        assertEquals(PublicMarketAccess.ACTIVE, legacyReader.marketAccess(sui.marketId))
        assertEquals(emptyBook, legacyReader.orderBook(sui.marketId))
        assertEquals(emptyList(), emptyBook.asks)
        assertEquals(OrderQueryCode.NO_SETTLED_TRADE_AS_OF, reader.latestTrade(sui.marketId).code)
        for (interval in CandleInterval.entries) {
            val candles = reader.candles(sui.marketId, interval, 60)
            assertEquals(interval.shift(candles.to, -60), candles.from)
            assertEquals(emptyList(), candles.result.candles)
        }
        assertFalse(publisher.publishCatalog(previous))
        assertTrue(publisher.publishCatalog(next))
        val catalogKey = "exchange:market-data:v1:41:42:active-catalog"
        val current = redis.execInContainer("redis-cli", "GET", catalogKey)
        assertEquals(0, current.exitCode)
        val canonical = current.stdout.trim()
        val numericVersion = canonical.replace("\"${next.configurationVersion}\"", next.configurationVersion)
        val fractionalScale = canonical.replace("\"baseAssetScale\":9", "\"baseAssetScale\":9.5")
        val noMarkets = """{"configurationVersion":"${next.configurationVersion}","markets":[]}"""
        for (damagedCatalog in listOf(noMarkets, numericVersion, fractionalScale)) {
            val damaged = redis.execInContainer("redis-cli", "SET", catalogKey, damagedCatalog)
            assertEquals(0, damaged.exitCode)
            assertEquals(PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_INCONSISTENT), reader.catalog())
            assertEquals(PublicMarketAccess.CATALOG_UNAVAILABLE, reader.marketAccess(sui.marketId))
            assertEquals(OrderQueryCode.QUERY_INCONSISTENT, reader.orderBook(sui.marketId).code)
            if (damagedCatalog != numericVersion) assertFalse(publisher.publishCatalog(previous))
            assertTrue(publisher.publishCatalog(next))
            assertEquals(PublicMarketCatalogRead.Ready(next), reader.catalog())
        }
        val later = System.currentTimeMillis()
        val lastBook = emptyBook.copy(asOfMatchingResultSequence = Long.MAX_VALUE)
        publisher.writeBook(sui.marketId, lastBook, later, next.configurationVersion)
        val staleBook = emptyBook.copy(asOfMatchingResultSequence = Long.MAX_VALUE - 1L)
        publisher.writeBook(sui.marketId, staleBook, later + 1L, next.configurationVersion)
        assertEquals(lastBook, reader.orderBook(sui.marketId))
        val brokenStale = staleBook.copy(bids = listOf(PublicOrderBookLevel(-1, "1")))
        publisher.writeBook(sui.marketId, brokenStale, later + 1L, next.configurationVersion)
        assertEquals(lastBook, reader.orderBook(sui.marketId))
        val unavailable = PublicOrderBookQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
        publisher.writeBook(sui.marketId, unavailable, later + 2L, next.configurationVersion)
        publisher.writeBook(sui.marketId, staleBook, later + 3L, next.configurationVersion)
        assertEquals(unavailable, reader.orderBook(sui.marketId))

        val interval = CandleInterval.ONE_MINUTE
        val latest = candleWindow(sui.marketId, interval, sequence = 10L, source = 15L)
        publisher.writeCandles(sui.marketId, interval, latest, later, next.configurationVersion)
        val staleWindow = candleWindow(sui.marketId, interval, sequence = 11L, source = 14L)
        publisher.writeCandles(sui.marketId, interval, staleWindow, later + 1L, next.configurationVersion)
        assertEquals(latest, reader.candles(sui.marketId, interval, RedisMarketDataCache.CANDLE_HISTORY_COUNT))
        val brokenStaleWindow = candleWindow(sui.marketId, interval, sequence = 16L, source = 13L)
        publisher.writeCandles(sui.marketId, interval, brokenStaleWindow, later + 2L, next.configurationVersion)
        assertEquals(latest, reader.candles(sui.marketId, interval, RedisMarketDataCache.CANDLE_HISTORY_COUNT))

        assertEquals(0, redis.execInContainer("redis-cli", "FLUSHDB").exitCode)
        assertEquals(notReady, reader.catalog())
        newLegacyReader().use { coldReader ->
            assertEquals(PublicMarketAccess.CATALOG_UNAVAILABLE, coldReader.marketAccess(btc.marketId))
            assertEquals(OrderQueryCode.QUERY_NOT_READY, coldReader.orderBook(btc.marketId).code)
            assertEquals(OrderQueryCode.QUERY_NOT_READY, coldReader.orderBook(sui.marketId).code)
        }
        publisher.writeBook(btc.marketId, legacyBook, System.currentTimeMillis())
        assertEquals(OrderQueryCode.QUERY_NOT_READY, legacyReader.orderBook(btc.marketId).code)
        assertEquals(PublicMarketAccess.CATALOG_UNAVAILABLE, legacyReader.marketAccess(btc.marketId))
        assertFalse(publisher.publishCatalog(next))
        publishEmptyMarket(publisher, btc.marketId, next.configurationVersion, sequence = 12L)
        publishEmptyMarket(publisher, sui.marketId, next.configurationVersion)
        assertTrue(publisher.publishCatalog(next))
        assertEquals(PublicMarketCatalogRead.Ready(next), reader.catalog())
    }

    @Test
    fun `같은 구성에서 정책을 교체할 때 공개 지문과 64비트 버전을 검증하고 회원 조건은 게시하지 않는다`() {
        val lineage = ClusterLineage(41, 42)
        val json = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
        val market = PublicMarket("B-Q", "B", "Q", 0, 0, "1", "1", false)
        val original = PublicMarketCatalog("1", listOf(market))
        val source =
            object : PublicMarketCatalogSource {
                override fun read() = original

                override fun publishIfCurrent(
                    catalog: PublicMarketCatalog,
                    publish: () -> Unit,
                ) {
                    if (catalog == original) publish()
                }
            }
        val version = 9_007_199_254_740_992L
        val rules =
            PolicyMarket(
                MarketId("B-Q"),
                AssetId("B"),
                AssetId("Q"),
                1,
                10,
                null,
                PolicyMarketStatus.OPEN,
                version,
                listOf(PriceTickBand(10, 10)),
                listOf(PolicyLimit(OrderType.LIMIT, Side.BUY, 1_000, 9_000, setOf(TimeInForce.GTC))),
                "private-schedule",
                1,
                mapOf("PRIVATE" to MakerTakerFeeRates(FeeRate(300), FeeRate(500))),
            )
        val release =
            TradingPolicyRelease(
                version,
                version - 1,
                1,
                "a".repeat(64),
                "PRIVATE",
                listOf(PolicyAsset(AssetId("B"), 0, "B", true), PolicyAsset(AssetId("Q"), 0, "Q", true)),
                listOf(PolicyTier("PRIVATE", "private-name", true)),
                listOf(rules),
            )
        CatalogRedis().use { redis ->
            redis.start()
            val url = "redis://${redis.host}:${redis.getMappedPort(6379)}"
            RedisMarketDataCache(url, lineage, json).use { cache ->
                publishEmptyMarket(cache, market.marketId, "1")
                val seed = release.copy(version = 0, parentVersion = 0)
                val initialHash = cache.publishPolicy(seed, source)
                assertEquals(PublicMarketCatalogRead.Ready(original), cache.catalog())
                assertFailsWith<IllegalStateException> { cache.publishPolicy(release, source, initialHash) }
                val hash = cache.publishPolicy(release, source)
                assertEquals(hash, cache.publishPolicy(release, source))
                val next = release.copy(version = version + 1, parentVersion = version)
                val latest = cache.publishPolicy(next, source)
                assertNotEquals(hash, latest)
                val catalog = (cache.catalog() as PublicMarketCatalogRead.Ready).catalog
                assertEquals(latest, catalog.publicHash)
                assertEquals("9007199254740993", catalog.policyVersion)
                assertEquals(
                    "10",
                    catalog.markets
                        .single()
                        .rules
                        ?.entryStep,
                )
                assertEquals(OrderQueryCode.ORDER_BOOK_FOUND, cache.orderBook(market.marketId).code)
                assertFailsWith<IllegalStateException> { cache.publishPolicy(release, source) }
                val conflict = next.copy(markets = listOf(rules.copy(entryStep = 20)))
                assertFailsWith<IllegalStateException> { cache.publishPolicy(conflict, source) }
                assertFalse(cache.publishCatalog(original))
                val key = MarketDataKeys(lineage).catalogKey
                val raw = redis.execInContainer("redis-cli", "GET", key).stdout.trim()
                assertFalse(raw.contains("private", ignoreCase = true))
                assertFalse(raw.contains("fee", ignoreCase = true))
                val damaged = raw.replace("1000", "2000")
                assertNotEquals(raw, damaged)
                assertEquals(0, redis.execInContainer("redis-cli", "SET", key, damaged).exitCode)
                assertEquals(PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_INCONSISTENT), cache.catalog())
                assertEquals(latest, cache.publishPolicy(next, source))
            }
        }
    }

    private fun publishEmptyMarket(
        publisher: RedisMarketDataCache,
        market: String,
        version: String,
        sequence: Long = 0L,
    ) {
        val observed = System.currentTimeMillis()
        val book = PublicOrderBookQueryResult(OrderQueryCode.ORDER_BOOK_FOUND, market, sequence, emptyList(), emptyList())
        publisher.writeBook(market, book, observed, version)
        val latest = LatestSettledTradeQueryResult(OrderQueryCode.NO_SETTLED_TRADE_AS_OF, market, 0L)
        publisher.writeLatestTrade(market, latest, observed, version)
        for (interval in CandleInterval.entries) {
            publisher.writeCandles(market, interval, candleWindow(market, interval, 0L, 0L), observed, version)
        }
    }

    private fun candleWindow(
        market: String,
        interval: CandleInterval,
        sequence: Long,
        source: Long,
    ): CandleQueryWindow {
        val to = interval.shift(interval.start(Instant.now()), 1L)
        return CandleQueryWindow(
            interval.shift(to, -RedisMarketDataCache.CANDLE_HISTORY_COUNT.toLong()),
            to,
            CandleQueryResult(OrderQueryCode.CANDLES_FOUND, market, interval.code, sequence, source, emptyList()),
        )
    }

    private class CatalogRedis : GenericContainer<CatalogRedis>("redis:7.4-alpine") {
        init {
            withExposedPorts(6379)
        }
    }
}
