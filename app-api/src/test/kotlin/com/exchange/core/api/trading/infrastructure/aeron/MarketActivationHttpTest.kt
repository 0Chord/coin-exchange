package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentSplitTradingNode
import com.exchange.core.api.trading.infrastructure.aeron.identity.BoundedExecutionIdentity
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.DatagramSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarketActivationHttpTest {
    @TempDir lateinit var directory: Path
    private val json = JsonMapper.builder().build()
    private val fundsLineage = ClusterLineage(41, 42)
    private val basePort by lazy { availablePorts() }
    private val btc = "BTC-USDT"
    private val added = listOf("SUI-BTC", "SUI-USDT", "SUI-KRW", "ZETA-USDT")

    @Test
    fun `기존 Archive와 원장 위에 마켓을 추가하고 공개 WAS 두 대가 같은 시세를 받는다`() {
        val initial = manifest(1, listOf(btc))
        val combined = manifest(2, listOf(btc) + added, initial.configurationMarkets)
        val initialFile = writeManifest("initial", initial)
        val combinedFile = writeManifest("combined", combined)
        OrderQueryTestDatabase(socketTimeoutSeconds = 2, keepHostPortOnStop = true).use { db ->
            MarketRedis().use { redis ->
                redis.start()
                val redisUrl = "redis://${redis.host}:${redis.getMappedPort(6379)}"
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().use { http ->
                    val original = order("buyer", "BUY", 1, 1, 3)
                    val (originalOrder, registeredSha) =
                        withMarketNodes(initialFile, null, db, redisUrl) { was, funds, matching ->
                            initialize(funds, matching, was)
                            fund(funds, "buyer", "USDT", 1_000)
                            issueChannel(http, was.url, "buyer")
                            val response = send(http, was.url + "/markets/$btc/orders", original)
                            assertEquals(202, response.statusCode(), response.body())
                            val orderId = tree(response).path("orderId").asString()
                            awaitOrder(http, was.url, btc, orderId, "RESTING")
                            assertBalance(http, was.url, "buyer", "USDT", 700, 300)
                            val catalog = awaitCatalog(http, was.url, 1)
                            assertEquals(listOf(btc), marketIds(catalog))
                            assertEquals(
                                6,
                                catalog
                                    .path("markets")
                                    .path(0)
                                    .path("quoteAssetScale")
                                    .intValue(),
                            )
                            val registration =
                                send(
                                    http,
                                    was.url.removeSuffix(API) + "/api/admin/market-configurations/2",
                                    registrationBody(combined),
                                    method = "PUT",
                                )
                            assertEquals(200, registration.statusCode(), registration.body())
                            assertEquals(listOf(btc), marketIds(awaitCatalog(http, was.url, 1)))
                            orderId to tree(registration).path("sha256").asString()
                        }
                    val oldBatches = ledgerPrefix(db)
                    assertTrue(oldBatches.isNotEmpty())
                    withMarketNodes(combinedFile, initialFile, db, redisUrl) { was, funds, _ ->
                        val stalled = send(http, was.url + "/markets/SUI-KRW/orders", order("buyer", "BUY", 2, 2, 1))
                        assertEquals(503, stalled.statusCode(), stalled.body())
                        activate(http, was.url, registeredSha)
                        val catalog = awaitCatalog(http, was.url, 2)
                        assertEquals((listOf(btc) + added).sorted(), marketIds(catalog))
                        assertEquals(oldBatches, ledgerPrefix(db))
                        awaitOrder(http, was.url, btc, originalOrder, "RESTING")
                        assertBalance(http, was.url, "buyer", "USDT", 700, 300)

                        val replay = send(http, was.url + "/markets/$btc/orders", original)
                        assertEquals(202, replay.statusCode(), replay.body())
                        assertEquals(originalOrder, tree(replay).path("orderId").asString())
                        val stale = send(http, was.url + "/markets/$btc/orders", order("buyer", "BUY", 2, 1, 1))
                        assertEquals(409, stale.statusCode(), stale.body())
                        assertEquals("EXECUTION_CONTEXT_MISMATCH", tree(stale).path("reason").asString())
                        assertEquals(oldBatches, ledgerPrefix(db))

                        val cancel = """{"userId":"buyer","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":2}"""
                        val cancelUrl = was.url + "/markets/$btc/orders/$originalOrder/cancel"
                        val accepted = send(http, cancelUrl, cancel)
                        assertEquals(202, accepted.statusCode(), accepted.body())
                        val cancelled = awaitOrder(http, was.url, btc, originalOrder, "CANCELLED")
                        assertEquals(3L, cancelled.path("cancelledQuantity").longValue())
                        assertBalance(http, was.url, "buyer", "USDT", 1_000, 0)
                        val repeatedCancel = send(http, cancelUrl, cancel)
                        assertEquals(202, repeatedCancel.statusCode(), repeatedCancel.body())
                        assertEquals(tree(accepted).path("cancelId"), tree(repeatedCancel).path("cancelId"))
                        assertEquals(oldBatches.size + 1, ledgerPrefix(db).size)

                        fund(funds, "seller", "SUI", 10)
                        fund(funds, "demo", "USDT", 1_000)
                        fund(funds, "demo", "KRW", 1_000)
                        for (channel in 0..2) issueChannel(http, was.url, "seller", channel)
                        val first = send(http, was.url + "/markets/SUI-BTC/orders", order("seller", "SELL", 1, 2, 7))
                        assertEquals(202, first.statusCode(), first.body())
                        val overspendRequest = request(was.url + "/markets/SUI-USDT/orders", order("seller", "SELL", 1, 2, 7, channel = 1))
                        val restRequest = request(was.url + "/markets/SUI-KRW/orders", order("seller", "SELL", 1, 2, 3, channel = 2))
                        val racingOverspend = http.sendAsync(overspendRequest, HttpResponse.BodyHandlers.ofString())
                        val racingRest = http.sendAsync(restRequest, HttpResponse.BodyHandlers.ofString())
                        val overspend = racingOverspend.get(10, TimeUnit.SECONDS)
                        val rest = racingRest.get(10, TimeUnit.SECONDS)
                        assertEquals(422, overspend.statusCode(), overspend.body())
                        assertEquals(202, rest.statusCode(), rest.body())
                        val askOrder = tree(rest).path("orderId").asString()
                        awaitOrder(http, was.url, "SUI-KRW", askOrder, "RESTING")
                        assertBalance(http, was.url, "seller", "SUI", 0, 10)
                        assertEmptySettlement(http, was.url, "SUI-KRW")
                        assertPublicWases(http, db, redisUrl, expectedCatalog = catalog)
                        val beforeBrowser = ledgerPrefix(db)
                        if (runLiveBrowserIfConfigured(was.url.removeSuffix(API))) {
                            val afterBrowser = ledgerPrefix(db)
                            assertEquals(beforeBrowser, afterBrowser.take(beforeBrowser.size))
                            assertEquals(2, afterBrowser.size - beforeBrowser.size)
                        }
                        assertEquals(0, redis.execInContainer("redis-cli", "FLUSHDB").exitCode)
                        assertEquals(catalog, awaitCatalog(http, was.url, 2))
                        fund(funds, "taker", "KRW", 1_000)
                        issueChannel(http, was.url, "taker")
                        val crossing = send(http, was.url + "/markets/SUI-KRW/orders", order("taker", "BUY", 1, 2, 1))
                        assertEquals(202, crossing.statusCode(), crossing.body())
                        awaitOrder(http, was.url, "SUI-KRW", tree(crossing).path("orderId").asString(), "FILLED")
                        assertBalance(http, was.url, "taker", "KRW", 900, 0)
                        assertBalance(http, was.url, "taker", "SUI", 1, 0)
                        assertBalance(http, was.url, "seller", "SUI", 0, 9)
                        val latest =
                            awaitJson(http, was.url + "/markets/SUI-KRW/trades/latest") {
                                it.path("code").asString() == "LATEST_SETTLED_TRADE"
                            }
                        assertEquals(100L, latest.path("trade").path("price").longValue())
                        tradeAdditionalMarket(http, was.url, funds)
                        fund(funds, "taker", "BTC", 300)
                        val btcQuote = send(http, was.url + "/markets/SUI-BTC/orders", order("taker", "BUY", 4, 2, 2))
                        assertEquals(202, btcQuote.statusCode(), btcQuote.body())
                        awaitOrder(http, was.url, "SUI-BTC", tree(btcQuote).path("orderId").asString(), "FILLED")
                        assertBalance(http, was.url, "taker", "BTC", 100, 0)
                        val btcBase = send(http, was.url + "/markets/$btc/orders", order("taker", "SELL", 5, 2, 101))
                        assertEquals(422, btcBase.statusCode(), btcBase.body())
                        assertBalance(http, was.url, "taker", "BTC", 100, 0)
                    }
                }
            }
        }
    }

    private data class RunningWas(
        val url: String,
        val settings: SplitTradingNodeSettings,
    )

    private fun <T> withMarketNodes(
        current: Path,
        previous: Path?,
        db: OrderQueryTestDatabase,
        redisUrl: String,
        work: (RunningWas, SplitOrderDeliveryClient, SplitOrderDeliveryClient) -> T,
    ): T {
        val fundsEnvironment = environment(current, previous, TradingServiceRole.FUNDS)
        val matchingEnvironment = environment(current, previous, TradingServiceRole.MATCHING)
        val fundsSettings = SplitClusterSettings(fundsEnvironment).node()
        val matchingSettings = SplitClusterSettings(matchingEnvironment).node()
        val propertyFiles =
            listOf(fundsEnvironment, matchingEnvironment).mapIndexed { index, values ->
                directory.resolve("node-$index.properties").also { file ->
                    val properties = Properties().apply { putAll(values) }
                    Files.newOutputStream(file).use { properties.store(it, null) }
                }
            }
        DevelopmentSplitTradingNode.start(fundsSettings).use { fundsNode ->
            DevelopmentSplitTradingNode.start(matchingSettings).use { matchingNode ->
                val driverContext =
                    MediaDriver
                        .Context()
                        .aeronDirectoryName(directory.resolve("activation-client").toString())
                        .dirDeleteOnShutdown(true)
                        .threadingMode(ThreadingMode.SHARED)
                MediaDriver.launch(driverContext).use { driver ->
                    val fundsEndpoint = endpoint(driver, fundsSettings, fundsSettings.fundsIngressEndpoints)
                    val matchingEndpoint = endpoint(driver, matchingSettings, matchingSettings.matchingIngressEndpoints)
                    SplitOrderDeliveryClient(fundsEndpoint, 10_000).use { funds ->
                        SplitOrderDeliveryClient(matchingEndpoint, 10_000).use { matching ->
                            val markets = fundsSettings.configuration.topology.fundsManifest.markets
                            val properties =
                                db.properties +
                                    mapOf(
                                        "exchange.order-query.supported-markets" to markets.joinToString(",") { it.market.marketId.value },
                                        "exchange.order-query.source" to "archive",
                                        "exchange.order-query.consumer-id" to "activation-test",
                                        "exchange.order-query.archive-node-configs" to propertyFiles.joinToString(","),
                                        "exchange.order-query.order-book-enabled" to "true",
                                        "exchange.market-data.redis-url" to redisUrl,
                                        "exchange.market-data.redis-publisher" to "true",
                                        "exchange.market-data.legacy-asset-scales" to "USDT=6",
                                        "exchange.market-admin.enabled" to "true",
                                        "FUNDING_MARKET_DB_URL" to db.properties.getValue("spring.datasource.url"),
                                        "FUNDING_MARKET_DB_USER" to db.properties.getValue("spring.datasource.username"),
                                        "FUNDING_MARKET_DB_PASSWORD" to db.properties.getValue("spring.datasource.password"),
                                        "TRADING_GATEWAY_RUN_ROOT" to directory.resolve("gateway-${previous != null}").toString(),
                                        "TRADING_GATEWAY_INGRESS_ENDPOINTS" to fundsSettings.fundsIngressEndpoints,
                                        "TRADING_GATEWAY_EGRESS_ENDPOINT" to "127.0.0.1:${basePort + 32}",
                                        "server.port" to "0",
                                        "spring.main.banner-mode" to "off",
                                        "logging.level.root" to "ERROR",
                                    )
                            application().run(*properties.map { (key, value) -> "--$key=$value" }.toTypedArray()).use { context ->
                                try {
                                    return work(RunningWas(origin(context) + API, fundsSettings), funds, matching)
                                } catch (failure: Throwable) {
                                    fundsNode.error?.let { failure.addSuppressed(it) }
                                    matchingNode.error?.let { failure.addSuppressed(it) }
                                    throw failure
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun initialize(
        funds: SplitOrderDeliveryClient,
        matching: SplitOrderDeliveryClient,
        was: RunningWas,
    ) {
        val command = SplitOrderDeliveryCommand.InitializeRole(was.settings.configuration.topologySha256)
        for (client in listOf(matching, funds)) assertEquals("INITIALIZED", client.request(command).code)
    }

    private fun activate(
        http: HttpClient,
        wasUrl: String,
        sha256: String,
    ) {
        val url = wasUrl.removeSuffix(API) + "/api/admin/market-configurations/2/activation"
        val body = """{"sha256":"$sha256"}"""
        awaitJson(http, url) { it.path("stage").asString() in setOf("REGISTERED", "PREPARING") }
        val accepted = send(http, url, body, method = "PUT")
        assertEquals(200, accepted.statusCode(), accepted.body())
        awaitJson(http, url) { it.path("stage").asString() == "ACTIVE" }
        val repeated = send(http, url, body, method = "PUT")
        assertEquals(200, repeated.statusCode(), repeated.body())
        assertEquals("ACTIVE", tree(repeated).path("stage").asString())
    }

    private fun tradeAdditionalMarket(
        http: HttpClient,
        url: String,
        funds: SplitOrderDeliveryClient,
    ) {
        val orders = url + "/markets/ZETA-USDT/orders"
        fund(funds, "taker", "USDT", 1_000)
        fund(funds, "zeta-seller", "ZETA", 1)
        issueChannel(http, url, "zeta-seller")
        val buy = send(http, orders, order("taker", "BUY", 2, 2, 2))
        assertEquals(202, buy.statusCode(), buy.body())
        val orderId = tree(buy).path("orderId").asString()
        awaitOrder(http, url, "ZETA-USDT", orderId, "RESTING")
        val sell = send(http, orders, order("zeta-seller", "SELL", 1, 2, 1))
        assertEquals(202, sell.statusCode(), sell.body())
        awaitOrder(http, url, "ZETA-USDT", orderId, "PARTIALLY_FILLED")
        val cancel = """{"userId":"taker","channel":0,"epoch":1,"sequence":3,"expectedConfigurationVersion":2}"""
        val result = send(http, "$orders/$orderId/cancel", cancel)
        assertEquals(202, result.statusCode(), result.body())
        awaitOrder(http, url, "ZETA-USDT", orderId, "CANCELLED")
        assertBalance(http, url, "taker", "USDT", 900, 0)
        assertBalance(http, url, "taker", "ZETA", 1, 0)
    }

    private fun assertPublicWases(
        http: HttpClient,
        database: OrderQueryTestDatabase,
        redisUrl: String,
        expectedCatalog: JsonNode,
    ) {
        val calls = AtomicInteger()

        fun delivery(useLegacyConfig: Boolean): ConfigurableApplicationContext =
            application().guardMarketDataJdbc(calls) { true }.run(
                "--server.port=0",
                "--spring.main.banner-mode=off",
                "--logging.level.root=ERROR",
                "--exchange.market-data.delivery-only=true",
                "--exchange.market-data.redis-url=$redisUrl",
                "--exchange.order-query.funds-lineage-high=${fundsLineage.high}",
                "--exchange.order-query.funds-lineage-low=${fundsLineage.low}",
                "--spring.datasource.url=${database.properties.getValue("spring.datasource.url")}",
                *(if (useLegacyConfig) arrayOf("--exchange.order-query.supported-markets=BTC-USDT") else emptyArray()),
            )

        for (legacy in listOf(false, true)) {
            delivery(useLegacyConfig = legacy).use { was ->
                val url = origin(was) + API
                for (market in marketIds(expectedCatalog)) {
                    val ticker = send(http, "$url/markets/$market/trades/latest")
                    assertEquals(200, ticker.statusCode(), ticker.body())
                    assertEquals(market, tree(ticker).path("marketId").asString())
                    for (interval in CandleInterval.entries) {
                        val path = "$url/markets/$market/candles?interval=${interval.code}&count=200"
                        val candles = awaitJson(http, path) { it.path("code").asString() == "CANDLES_FOUND" }
                        assertEquals(market, candles.path("marketId").asString())
                        assertEquals(interval.code, candles.path("interval").asString())
                        val to = Instant.parse(candles.path("to").asString())
                        assertEquals(interval.shift(to, -200), Instant.parse(candles.path("from").asString()))
                    }
                }
            }
        }
        database.whileStopped {
            delivery(useLegacyConfig = false).use { first ->
                delivery(useLegacyConfig = true).use { second ->
                    for (was in listOf(first, second)) {
                        val url = origin(was)
                        val catalog = send(http, url + API + "/markets")
                        assertEquals(200, catalog.statusCode(), catalog.body())
                        assertEquals(expectedCatalog, tree(catalog))
                        for (market in marketIds(expectedCatalog)) {
                            val book = send(http, url + API + "/markets/$market/order-book")
                            assertEquals(200, book.statusCode(), book.body())
                            assertEquals(market, tree(book).path("marketId").asString())
                        }
                        MarketDataSocketProbe(http, url, json).use { socket ->
                            socket.subscribe("old", marketId = btc)
                            socket.receive("BTC 호가") { frame(it, "old", "orderBook") }
                            socket.subscribe("selected", interval = "5m", marketId = "SUI-KRW")
                            val book = socket.receive("SUI/KRW 호가") { frame(it, "selected", "orderBook") }
                            assertEquals(
                                "100",
                                book
                                    .path("asks")
                                    .path(0)
                                    .path("price")
                                    .asString(),
                            )
                        }
                    }
                }
            }
        }
        assertEquals(0, calls.get())
    }

    private fun frame(
        message: JsonNode,
        id: String,
        topic: String,
    ): Boolean =
        message.path("type").asString() == "snapshot" && message.path("subscriptionId").asString() == id &&
            message.path("topic").asString() == topic

    private fun assertEmptySettlement(
        http: HttpClient,
        url: String,
        market: String,
    ) {
        val response = send(http, url + "/markets/$market/trades/latest")
        assertEquals(200, response.statusCode(), response.body())
        assertEquals("NO_SETTLED_TRADE_AS_OF", tree(response).path("code").asString())
    }

    private fun awaitOrder(
        http: HttpClient,
        url: String,
        market: String,
        order: String,
        state: String,
    ): JsonNode =
        awaitJson(http, url + "/markets/$market/orders/$order") {
            it.path("state").asString() == state && it.path("financialStatus").asString() == "APPLIED"
        }

    private fun assertBalance(
        http: HttpClient,
        url: String,
        user: String,
        asset: String,
        available: Long,
        reserved: Long,
    ) {
        awaitJson(http, url + "/users/$user/balances/$asset") {
            it.path("available").longValue() == available && it.path("reserved").longValue() == reserved
        }
    }

    private fun awaitCatalog(
        http: HttpClient,
        url: String,
        version: Long,
    ): JsonNode = awaitJson(http, url + "/markets") { it.path("configurationVersion").asString() == version.toString() }

    private fun awaitJson(
        http: HttpClient,
        url: String,
        ready: (JsonNode) -> Boolean,
    ): JsonNode {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
        var last: HttpResponse<String>? = null
        while (System.nanoTime() < deadline) {
            val response = send(http, url)
            last = response
            if (response.statusCode() == 200) {
                val body = tree(response)
                if (ready(body)) return body
            }
            Thread.sleep(50)
        }
        error("$url 응답 제한 시간 초과: ${last?.statusCode()} ${last?.body()}")
    }

    private fun endpoint(
        driver: MediaDriver,
        settings: SplitTradingNodeSettings,
        ingress: String,
    ): SplitOrderDeliveryEndpoint = SplitOrderDeliveryEndpoint(driver.aeronDirectoryName(), ingress, "127.0.0.1:0", settings.clusterId, 2)

    private fun fund(
        client: SplitOrderDeliveryClient,
        user: String,
        asset: String,
        amount: Long,
    ) {
        val opening = OpeningBalance("$user-$asset", UserId(user), AssetId(asset), Amount(amount))
        val payload = DevelopmentBalanceCommandPayload(opening, "opening-$user-$asset", Instant.EPOCH)
        val command = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))
        assertEquals("PREPARED", client.request(command).code)
    }

    private fun issueChannel(
        http: HttpClient,
        url: String,
        user: String,
        channel: Int = 0,
    ) {
        val response = send(http, url + "/channels/$channel/epoch", """{"userId":"$user","expectedEpoch":0}""")
        assertEquals(200, response.statusCode(), response.body())
        assertEquals(1L, tree(response).path("epoch").longValue())
    }

    private fun order(
        user: String,
        side: String,
        sequence: Long,
        version: Long,
        quantity: Long,
        channel: Int = 0,
    ): String =
        """{"userId":"$user","channel":$channel,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":$version,"side":"$side",""" +
            """"orderType":"LIMIT","timeInForce":"GTC","price":100,"quantity":$quantity}"""

    private fun tree(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

    private fun send(
        http: HttpClient,
        url: String,
        body: String? = null,
        method: String = "POST",
    ): HttpResponse<String> = http.send(request(url, body, method), HttpResponse.BodyHandlers.ofString())

    private fun request(
        url: String,
        body: String?,
        method: String = "POST",
    ): HttpRequest {
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
        if (body ==
            null
        ) {
            request.GET()
        } else {
            request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body))
        }
        return request.build()
    }

    private fun marketIds(catalog: JsonNode): List<String> {
        val markets = catalog.path("markets")
        return (0 until markets.size()).map { index -> markets.path(index).path("marketId").asString() }
    }

    private data class StoredLedgerBatch(
        val sequence: Long,
        val logPosition: Long,
        val transactions: String,
    )

    private fun ledgerPrefix(db: OrderQueryTestDatabase): List<StoredLedgerBatch> =
        db.jdbc().query(
            "select sequence, log_position, transactions::text from order_query.funds_ledger_batch order by sequence",
        ) { rows, _ -> StoredLedgerBatch(rows.getLong(1), rows.getLong(2), rows.getString(3)) }

    private fun registrationBody(manifest: TradingClusterManifest): String =
        json.writeValueAsString(
            mapOf(
                "markets" to
                    manifest.markets.map { context ->
                        val market = context.market
                        mapOf(
                            "marketId" to market.marketId.value,
                            "baseAssetId" to market.baseAssetId.value,
                            "quoteAssetId" to market.quoteAssetId.value,
                            "baseQuantityScale" to market.baseAssetScale,
                            "quoteAssetScale" to manifest.assetScales.getValue(market.quoteAssetId),
                            "feePolicy" to
                                mapOf(
                                    "productType" to "SPOT",
                                    "feeTier" to "NORMAL",
                                    "scheduleVersion" to 1,
                                    "makerPartsPerMillion" to 0,
                                    "takerPartsPerMillion" to 0,
                                ),
                        )
                    },
            ),
        )

    private fun manifest(
        version: Long,
        markets: List<String>,
        before: Map<Long, Set<MarketId>> = emptyMap(),
    ): TradingClusterManifest {
        val policy = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO))
        val contexts =
            markets.mapIndexed { ordinal, id ->
                TradingMarketContext(
                    MarketDefinition(MarketId(id), AssetId(id.substringBefore('-')), AssetId(id.substringAfter('-')), 0),
                    policy,
                    ordinal,
                )
            }
        return TradingClusterManifest(
            fundsLineage,
            "activation-test",
            BoundedExecutionIdentity.artifactSha256,
            BoundedExecutionIdentity.schemaSha256,
            version,
            contexts,
            TradingResourceLimits(
                maxAccounts = 8,
                channelsPerAccount = 3,
                maxChannels = 8,
                requestWindow = 16,
                maxInboxEntries = 128,
                maxActiveOrders = 32,
                maxPendingOrders = 32,
                maxMarketActiveOrders = 32,
                maxMarketPendingOrders = 32,
                maxBalanceKeys = 32,
                maxPreparations = 16,
                maxMarkets = 5,
                maxAssets = 5,
            ),
            configurationMarkets = before + (version to contexts.map { it.market.marketId }.toSet()),
            configuredAssetScales =
                if (before.isEmpty()) {
                    emptyMap()
                } else {
                    contexts.map { it.market.quoteAssetId }.associateWith { asset ->
                        if (asset == AssetId("USDT")) 6 else 0
                    }
                },
        )
    }

    private fun writeManifest(
        name: String,
        manifest: TradingClusterManifest,
    ): Path = directory.resolve("$name.bin").also { Files.write(it, BoundedTradingStateCodec().encodeManifest(manifest)) }

    private fun environment(
        current: Path,
        previous: Path?,
        role: TradingServiceRole,
    ): Map<String, String> {
        val port = if (role == TradingServiceRole.FUNDS) basePort else basePort + 16
        return mapOf(
            "SPLIT_MODE" to "RESULT_SETTLEMENT_DEV",
            "SPLIT_ROLE" to role.name,
            "SPLIT_MANIFEST" to current.toString(),
            "SPLIT_INPUT_CONTRACT_VERSION" to "2",
            "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "65536",
            "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "65536",
            "SPLIT_MATCHING_LINEAGE_HIGH" to "51",
            "SPLIT_MATCHING_LINEAGE_LOW" to "52",
            "SPLIT_OWNERSHIP_EPOCH" to "1",
            "SPLIT_FUNDS_INGRESS" to "0=127.0.0.1:$basePort",
            "SPLIT_MATCHING_INGRESS" to "0=127.0.0.1:${basePort + 16}",
            "EXCHANGE_ORDER_QUERY_SOURCE" to "archive",
            "FUNDING_RUN_ROOT" to directory.resolve(role.name.lowercase()).toString(),
            "FUNDING_BASE_PORT" to port.toString(),
            "FUNDING_MEMBER_ID" to "0",
            "FUNDING_HOST" to "127.0.0.1",
            "FUNDING_MEMBERS" to "0,${(0..4).joinToString(",") { "127.0.0.1:${port + it}" }}",
            "FUNDING_RUN_ID" to "activation-test",
        ) +
            if (previous == null) {
                emptyMap()
            } else {
                mapOf(
                    "FUNDING_RECOVER_EXISTING" to "true",
                    "SPLIT_PREVIOUS_MANIFESTS" to previous.toString(),
                )
            }
    }

    private fun runLiveBrowserIfConfigured(origin: String): Boolean {
        val path = System.getenv("UPETHER_MARKET_ACTIVATION_BROWSER_RUNNER") ?: return false
        val runner =
            ProcessBuilder(path, origin)
                .inheritIO()
                .start()
        try {
            assertTrue(runner.waitFor(120, TimeUnit.SECONDS), "업이더 브라우저 확인 시간 초과")
            assertEquals(0, runner.exitValue())
            return true
        } finally {
            if (runner.isAlive) runner.destroyForcibly()
        }
    }

    private fun application(): SpringApplicationBuilder = SpringApplicationBuilder(ExchangeCoreApplication::class.java)

    private fun origin(context: ConfigurableApplicationContext): String =
        "http://127.0.0.1:${(context as ServletWebServerApplicationContext).webServer!!.port}"

    private fun availablePorts(): Int {
        repeat(100) {
            // Keep the reused cluster ports out of the OS ephemeral range used by the control clients.
            val port = ThreadLocalRandom.current().nextInt(16_000, 30_000)
            val held = mutableListOf<DatagramSocket>()
            try {
                for (offset in (0..10) + (16..26) + 32) held.add(DatagramSocket(port + offset))
                return port
            } catch (_: java.net.BindException) {
            } finally {
                held.forEach { it.close() }
            }
        }
        error("분리 자금·매칭·WAS 포트를 확보하지 못했습니다")
    }

    private class MarketRedis : GenericContainer<MarketRedis>("redis:7.4-alpine") {
        init {
            withExposedPorts(6379)
        }
    }

    companion object {
        private const val API = "/api/trading/v3"
    }
}
