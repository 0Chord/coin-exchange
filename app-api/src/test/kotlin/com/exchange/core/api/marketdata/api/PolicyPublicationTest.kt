package com.exchange.core.api.marketdata.api

import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.port.PolicyDelivery
import com.exchange.core.api.market.infrastructure.persistence.MarketConfigurationDatabaseSettings
import com.exchange.core.api.market.infrastructure.persistence.PostgresPolicyStore
import com.exchange.core.api.marketdata.application.model.PublicMarket
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.marketdata.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.infrastructure.aeron.MarketConfigurationDatabase
import com.exchange.core.api.trading.infrastructure.aeron.MarketDataSocketProbe
import com.exchange.core.api.trading.infrastructure.aeron.guardMarketDataJdbc
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.market.PriceTickBand
import com.exchange.core.marketdata.book.PublicOrderBookLevel
import com.exchange.core.marketdata.candle.CandleInterval
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyAsset
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.PolicyLimit
import com.exchange.core.trading.policy.PolicyMarket
import com.exchange.core.trading.policy.PolicyMarketStatus
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTier
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.ClusterLineage
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PolicyPublicationTest {
    private val json = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
    private val id = MarketId("BTC-KRW")
    private val original = PublicMarketCatalog("1", listOf(PublicMarket(id.value, "BTC", "KRW", 0, 0, "1", "1", false)))
    private val source =
        object : PublicMarketCatalogSource {
            override fun read() = original

            override fun publishIfCurrent(
                catalog: PublicMarketCatalog,
                publish: () -> Unit,
            ) {
                if (catalog == original) publish()
            }
        }
    private val market =
        PolicyMarket(
            id,
            AssetId("BTC"),
            AssetId("KRW"),
            1,
            1,
            null,
            PolicyMarketStatus.OPEN,
            0,
            listOf(PriceTickBand(1, 1)),
            Side.entries.map { PolicyLimit(OrderType.LIMIT, it, null, null, setOf(TimeInForce.GTC)) },
            "DEFAULT",
            1,
            mapOf("NORMAL" to MakerTakerFeeRates(FeeRate(300), FeeRate(700))),
        )
    private val initial =
        TradingPolicyRelease(
            0,
            0,
            1,
            "1".repeat(64),
            "NORMAL",
            listOf(PolicyAsset(market.baseAssetId, 0, "BTC", true), PolicyAsset(market.quoteAssetId, 0, "KRW", true)),
            listOf(PolicyTier("NORMAL", "Normal", true)),
            listOf(market),
        )

    @Test
    fun `Redis가 비어도 PostgreSQL에 확정한 공개 버전과 지문으로만 복구한다`() {
        withPublication { store, settings, redis, cache ->
            populate(cache)
            store.publishCurrentOrSeed { proof, hash -> cache.publishPolicy(proof.release, source, hash) }
            assertEquals(PublicMarketCatalogRead.Ready(original), cache.catalog())
            applyChange(store, 1, 10)
            store.publishCurrentOrSeed { proof, hash -> cache.publishPolicy(proof.release, source, hash) }
            val published = assertIs<PublicMarketCatalogRead.Ready>(cache.catalog())
            assertEquals("1", published.catalog.policyVersion)
            assertEquals(
                "10",
                published.catalog.markets
                    .single()
                    .priceTick,
            )
            assertEquals("PUBLISHED", store.status("change-1").stage)
            assertTrue(cache.hasVerifiedPublication(published.catalog))
            assertFalse(cache.hasVerifiedPublication(original))
            val unavailable = PublicOrderBookQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
            cache.writeBook(id.value, unavailable, System.currentTimeMillis() + 5, "1")
            assertFalse(cache.hasVerifiedPublication(published.catalog))
            assertEquals(0, redis.execInContainer("redis-cli", "FLUSHDB").exitCode)
            val resumed = PostgresPolicyStore(settings, "test", "1:2")
            assertFailsWith<IllegalStateException> {
                resumed.publishCurrentOrSeed { _, hash -> cache.publishPolicy(initial, source, hash) }
            }
            assertIs<PublicMarketCatalogRead.Unavailable>(cache.catalog())
            populate(cache)
            resumed.publishCurrentOrSeed { proof, hash ->
                assertEquals(published.catalog.publicHash, hash)
                cache.publishPolicy(proof.release, source, hash)
            }
            assertEquals(published, cache.catalog())
        }
    }

    @Test
    fun `공개 WAS 두 대는 거래 없이 바뀐 정책과 기존 호가를 JDBC 없이 전달하고 복구 후 재구독한다`() {
        withPublication { store, settings, redis, cache ->
            withReaders(redis.url) { http, first, second ->
                applyChange(store, 1, 5)
                val previous = store.active()
                publish(store, cache)
                MarketDataSocketProbe(http, first, json).use { socket ->
                    socket.subscribe("initial", marketId = id.value)
                    assertRevision(socket, "1")
                    assertSocketBook(socket)
                    for (url in listOf(first, second)) assertPublic(http, url, "1", "5")
                    applyChange(store, 2, 10)
                    publish(store, cache)
                    assertFailsWith<IllegalStateException> { cache.publishPolicy(previous, source) }
                    assertRevision(socket, "2")
                    for (url in listOf(first, second)) assertPublic(http, url, "2", "10")
                }
                assertEquals("OK", redis.execInContainer("redis-cli", "FLUSHDB").stdout.trim())
                populate(cache)
                val resumed = PostgresPolicyStore(settings, "test", "1:2")
                val failure =
                    assertFailsWith<IllegalStateException> {
                        resumed.publishCurrentOrSeed { _, hash -> cache.publishPolicy(previous, source, hash) }
                    }
                assertEquals("previously published policy fingerprint differs", failure.message)
                for (url in listOf(first, second)) get(http, url, expected = 503)
                publish(resumed, cache)
                MarketDataSocketProbe(http, second, json).use { socket ->
                    socket.subscribe("resumed", marketId = id.value)
                    assertRevision(socket, "2")
                    assertSocketBook(socket)
                    assertPublic(http, second, "2", "10")
                }
            }
        }
    }

    private fun withPublication(test: (PostgresPolicyStore, MarketConfigurationDatabaseSettings, Redis, RedisMarketDataCache) -> Unit) {
        MarketConfigurationDatabase().use { database ->
            val settings = MarketConfigurationDatabaseSettings.from(database.environment(1, ""))
            val store = PostgresPolicyStore(settings, "test", "1:2")
            store.initialize(initial, listOf(PolicyAssignment(id, 0, "3:4", 1)))
            Redis().use { redis ->
                redis.start()
                RedisMarketDataCache(redis.url, ClusterLineage(1, 2), json).use { cache ->
                    test(store, settings, redis, cache)
                }
            }
        }
    }

    private fun withReaders(
        url: String,
        test: (HttpClient, String, String) -> Unit,
    ) {
        val attempts = AtomicInteger()
        publicServer(url, attempts).use { a ->
            publicServer(url, attempts).use { b ->
                val first = "http://127.0.0.1:${a.webServer!!.port}"
                val second = "http://127.0.0.1:${b.webServer!!.port}"
                assertTrue(first != second)
                HttpClient.newHttpClient().use { http ->
                    test(http, first, second)
                }
            }
        }
        assertEquals(0, attempts.get())
    }

    private fun publicServer(
        url: String,
        attempts: AtomicInteger,
    ): ServletWebServerApplicationContext {
        val context =
            SpringApplicationBuilder(ExchangeCoreApplication::class.java)
                .guardMarketDataJdbc(attempts) { true }
                .run(
                    "--server.port=0",
                    "--spring.main.banner-mode=off",
                    "--logging.level.root=ERROR",
                    "--exchange.market-data.delivery-only=true",
                    "--exchange.market-data.redis-url=$url",
                    "--exchange.order-query.funds-lineage-high=1",
                    "--exchange.order-query.funds-lineage-low=2",
                )
        assertTrue(context.getBeansOfType(DataSource::class.java).isEmpty())
        return context as ServletWebServerApplicationContext
    }

    private fun publish(
        store: PostgresPolicyStore,
        cache: RedisMarketDataCache,
    ) {
        populate(cache)
        store.publishCurrentOrSeed { proof, hash -> cache.publishPolicy(proof.release, source, hash) }
    }

    private fun assertRevision(
        socket: MarketDataSocketProbe,
        revision: String,
    ) {
        val notice = socket.receive("정책 변경") { it.path("type").asString() == "marketRevision" }
        assertEquals(json.readTree("""{"type":"marketRevision","marketId":"${id.value}","marketRevision":"$revision"}"""), notice)
    }

    private fun assertSocketBook(socket: MarketDataSocketProbe) {
        val book = socket.receive("기존 호가") { it.path("topic").asString() == "orderBook" && it.path("state").asString() == "ready" }
        assertEquals("7", book.path("asOfMatchingResultSequence").asString())
        assertEquals(json.readTree("""[{"price":"5005","quantity":"3"}]"""), book.path("bids"))
    }

    private fun assertPublic(
        http: HttpClient,
        url: String,
        version: String,
        tick: String,
    ) {
        val catalog = get(http, url)
        assertEquals("1", catalog.path("configurationVersion").asString())
        assertEquals(version, catalog.path("policyVersion").asString())
        val market = catalog.path("markets").single()
        assertEquals(tick, market.path("priceTick").asString())
        assertEquals(version, market.path("rules").path("marketRevision").asString())
        val book = get(http, url, "/${id.value}/order-book")
        assertEquals("NO_SETTLED_TRADE_AS_OF", get(http, url, "/${id.value}/trades/latest").path("code").asString())
        assertEquals("CANDLES_FOUND", get(http, url, "/${id.value}/candles").path("code").asString())
        assertEquals(7L, book.path("asOfMatchingResultSequence").asLong())
        assertEquals(json.readTree("""[{"price":5005,"quantity":"3"}]"""), book.path("bids"))
    }

    private fun get(
        http: HttpClient,
        url: String,
        path: String = "",
        expected: Int = 200,
    ): JsonNode {
        val request = HttpRequest.newBuilder(URI.create("$url/api/trading/v3/markets$path")).GET().build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(expected, response.statusCode(), response.body())
        val privateField = Regex(""""[a-zA-Z]*(fee|tier|member|userId|rates|schedule)[a-zA-Z]*"\s*:""", RegexOption.IGNORE_CASE)
        assertFalse(privateField.containsMatchIn(response.body()))
        assertFalse(response.body().contains("NORMAL"))
        return json.readTree(response.body())
    }

    private fun applyChange(
        store: PostgresPolicyStore,
        version: Long,
        tick: Long,
    ) {
        val draft = "draft-$version"
        val parent = version - 1
        val next =
            initial.copy(
                version = version,
                parentVersion = parent,
                markets = listOf(market.copy(bands = listOf(PriceTickBand(tick, tick)))),
            )
        val review = store.edit(draft, PolicyDraft(0, 1, parent, "change tick", next), "editor")
        store.approve(version, PolicyApproval(draft, review.revision, review.sha256), "approver")
        store.request("change-$version", PolicyCommandKey(draft, review.revision, review.sha256, 1, parent, review.kind), "deployer")
        store.relay(
            PolicyDelivery { change, _ ->
                val hash = PolicyCodec.hash(PolicyCodec.encodeChange(change))
                PolicyDecision(change.changeSeq, change.changeId, hash, PolicyOutcome.APPLIED, 10 * version, 1, version)
            },
        )
    }

    private fun populate(cache: RedisMarketDataCache) {
        val now = System.currentTimeMillis()
        val book =
            PublicOrderBookQueryResult(OrderQueryCode.ORDER_BOOK_FOUND, id.value, 7, listOf(PublicOrderBookLevel(5005, "3")), emptyList())
        cache.writeBook(id.value, book, now, "1")
        cache.writeLatestTrade(id.value, LatestSettledTradeQueryResult(OrderQueryCode.NO_SETTLED_TRADE_AS_OF, id.value, 0), now, "1")
        for (period in CandleInterval.entries) {
            val end = period.shift(period.start(Instant.now()), 1)
            val start = period.shift(end, -RedisMarketDataCache.CANDLE_HISTORY_COUNT.toLong())
            val result = CandleQueryResult(OrderQueryCode.CANDLES_FOUND, id.value, period.code, 0, 0, emptyList())
            cache.writeCandles(id.value, period, CandleQueryWindow(start, end, result), now, "1")
        }
    }

    private class Redis : GenericContainer<Redis>("redis:7.4-alpine") {
        val url get() = "redis://$host:${getMappedPort(6379)}"

        init {
            withExposedPorts(6379)
        }
    }
}
