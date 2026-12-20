package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.ledger.stream.application.port.FundsLedgerPublisher
import com.exchange.core.api.market.fixture.MarketFixtures
import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.marketdata.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.model.market.Candle
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.infrastructure.aeron.archive.AeronSplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.archive.ArchiveReplayReuseMetrics
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveMember
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentSplitTradingNode
import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.feed.OrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.feed.OrderQuerySourceClient
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveFundsLedgerPublication
import com.exchange.core.api.trading.infrastructure.aeron.gateway.SplitFundsGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.BoundedGatewayTransport
import com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronGateway
import com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.TradingDrainOutcome
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.runtime.TradingAeronRuntime
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.AeronSplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.DevelopmentSplitResultDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecovery
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQueryRecoveryOrder
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.persistence.PostgresBalanceProjection
import com.exchange.core.api.trading.infrastructure.persistence.PostgresCandleProjection
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.reconciliation.LedgerReconciliation
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.LedgerReconciliationSnapshot
import com.exchange.core.ledger.reconciliation.ReconciliationItem
import com.exchange.core.ledger.reconciliation.ReconciliationStatus
import com.exchange.core.ledger.reconciliation.ReservationHold
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.market.MarketDefinition
import com.exchange.core.marketdata.candle.CandleInterval
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.recovery.FundsRoleRecoveryState
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import com.github.dockerjava.api.model.ExposedPort
import io.aeron.ChannelUri
import io.aeron.Image
import io.aeron.Publication
import io.aeron.cluster.ClusterControl
import io.aeron.cluster.RecordingLog
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.cluster.service.ClusteredService
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import io.aeron.logbuffer.FrameDescriptor
import io.aeron.logbuffer.Header
import io.lettuce.core.RedisCommandTimeoutException
import org.agrona.DirectBuffer
import org.agrona.concurrent.UnsafeBuffer
import org.aopalliance.intercept.MethodInterceptor
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.aop.framework.Advised
import org.springframework.beans.factory.BeanCreationException
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.beans.factory.support.AbstractBeanDefinition
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationListener
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.event.ContextClosedEvent
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.math.BigInteger
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import java.util.function.Supplier
import javax.sql.DataSource
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 제품 WAS·PostgreSQL과 실제 자금·매칭 노드를 연결한다. Archive 장애 사례는 역할별 세 멤버로 검증한다. */
class SplitFundsTradingHttpTest {
    @TempDir lateinit var directory: Path
    private val json = JsonMapper.builder().build()
    private val lineage = ClusterLineage(41, 42)
    private val testSettings: SplitTradingHttpTestSettings get() = SplitTradingHttpTestSettings(directory, lineage)

    @Test
    fun `공개 시세 WebSocket은 부분 체결·취소와 DB 복구를 같은 호가·봉으로 보여준다`() {
        withTradingNodes(archiveQuery = true) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    val foreignOrigin =
                        assertFailsWith<ExecutionException> {
                            http
                                .newWebSocketBuilder()
                                .header("Origin", "https://example.invalid")
                                .buildAsync(
                                    URI.create(url.replaceFirst("http://", "ws://") + "/api/trading/v3/market-data/ws"),
                                    object : WebSocket.Listener {},
                                ).get(5, TimeUnit.SECONDS)
                        }
                    assertEquals(403, assertIs<WebSocketHandshakeException>(foreignOrigin.cause).response.statusCode())
                    MarketDataSocketProbe(http, url, json).use { socket ->
                        socket.subscribe("s1")
                        assertWebSocketBook(http, url, socket, through = 0)

                        socket.send(
                            """{"op":"replaceSubscription","subscriptionId":"bad","marketId":"BTC-USDT","topics":["candles"],"interval":"2m"}""",
                        )
                        val rejected = socket.receive("지원하지 않는 봉 주기 오류") { it.path("type").asString() == "error" }
                        assertEquals("bad", rejected.path("subscriptionId").asString())
                        assertEquals("invalidSubscription", rejected.path("code").asString())

                        val seller = prepareLimitOrderBook(harness, http, url, "seller", "SELL", listOf(100L to 3L)).single()
                        assertWebSocketBook(http, url, socket, through = 1, askQuantity = 3)
                        val buyer = post(http, url, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", 1))
                        assertEquals(202, buyer.statusCode(), buyer.body())
                        awaitQuery(harness, http, url, seller, "PARTIALLY_FILLED", 1, 2, 0)
                        assertWebSocketBook(http, url, socket, through = 2, askQuantity = 2)
                        assertWebSocketCandles(http, url, socket, through = 2)

                        val jdbc = harness.database.jdbc()
                        checkNotNull(jdbc.dataSource).connection.use { connection ->
                            connection.autoCommit = false
                            try {
                                connection.createStatement().use { statement ->
                                    val updated =
                                        statement.executeUpdate("update order_query.candle set volume = 999 where interval_code = '1m'")
                                    assertEquals(1, updated)
                                }
                                MarketDataSocketProbe(http, url, json).use { joining ->
                                    joining.subscribe("during-rollback")
                                    assertWebSocketCandles(http, url, joining, through = 2, subscriptionId = "during-rollback")
                                }
                            } finally {
                                connection.rollback()
                            }
                        }

                        harness.database.whilePaused {
                            socket.receive("DB 중단 상태") {
                                it.path("topic").asString() == "candles" && it.path("state").asString() == "unavailable"
                            }
                            val cancel =
                                post(
                                    http,
                                    url,
                                    "/markets/BTC-USDT/orders/$seller/cancel",
                                    """{"userId":"seller","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}""",
                                )
                            assertEquals(202, cancel.statusCode(), cancel.body())
                            assertWebSocketBook(http, url, socket, through = 3)
                        }
                        assertWebSocketCandles(http, url, socket, through = 3)
                    }

                    MarketDataSocketProbe(http, url, json).use { reconnected ->
                        reconnected.subscribe("s2")
                        assertWebSocketBook(http, url, reconnected, through = 3, subscriptionId = "s2")
                        assertWebSocketCandles(http, url, reconnected, through = 3, subscriptionId = "s2")
                    }
                }
            }
        }
    }

    @Test
    fun `두 WAS는 JDBC 없이 Redis 시세를 받고 DB와 Redis 중단에서 복구한다`() {
        MarketDataRedis().use { redis ->
            redis.start()
            val url = "redis://${redis.host}:${redis.getMappedPort(6379)}/0"
            withTradingNodes(archiveQuery = true) { harness ->
                HttpClient.newHttpClient().use { http ->
                    verifyCachedMarketData(harness, http, redis, url)
                }
            }
        }
    }

    @Test
    fun `PostgreSQL이 멈춘 동안 공개 시세 WAS 두 대가 새로 기동한다`() {
        MarketDataRedis().use { redis ->
            redis.start()
            val redisUrl = "redis://${redis.host}:${redis.getMappedPort(6379)}/0"
            withTradingNodes(archiveQuery = true, restartableDatabase = true) { harness ->
                HttpClient.newHttpClient().use { http ->
                    val publisherArgs =
                        arrayOf(
                            "--exchange.market-data.redis-url=$redisUrl",
                            "--exchange.market-data.redis-publisher=true",
                        )
                    archiveBalanceWas(harness, run = 0, orderBookEnabled = true, extraArgs = publisherArgs).use { publisher ->
                        val publisherUrl = wasUrl(publisher)
                        val seller = prepareLimitOrderBook(harness, http, publisherUrl, "seller", "SELL", listOf(100L to 3L)).single()
                        val buyer = post(http, publisherUrl, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", 1))
                        assertEquals(202, buyer.statusCode(), buyer.body())
                        awaitQuery(harness, http, publisherUrl, seller, "PARTIALLY_FILLED", 1, 2, 0)
                        assertCachedLatestPrice(http, publisherUrl, through = 2)
                        assertCommittedChart(http, publisherUrl, through = 2, volume = 1, closingPrice = 100)
                        verifyPublicMarketDataColdBoot(harness, http, redisUrl, publisherUrl, seller)
                    }
                }
            }
        }
    }

    private fun verifyPublicMarketDataColdBoot(
        harness: TradingHarness,
        http: HttpClient,
        redisUrl: String,
        publisherUrl: String,
        seller: String,
    ) {
        val jdbcA = AtomicInteger()
        val jdbcB = AtomicInteger()
        val readers = mutableListOf<ConfigurableApplicationContext>()
        val sockets = mutableListOf<MarketDataSocketProbe>()
        val inheritedTradingArgs =
            harness.database.properties
                .filterKeys { it.startsWith("spring.datasource.") }
                .map { (key, value) -> "--$key=$value" }
                .toTypedArray() +
                arrayOf(
                    "--exchange.market-admin.enabled=true",
                    "--exchange.market-data.redis-publisher=true",
                    "--exchange.order-query.source=archive",
                    "--exchange.order-query.consumer-id=public-must-not-consume",
                    "--TRADING_GATEWAY_RUN_ROOT=${directory.resolve("public-market-a")}",
                    "--TRADING_GATEWAY_INGRESS_ENDPOINTS=${harness.fundsSettings.fundsIngressEndpoints}",
                    "--TRADING_GATEWAY_EGRESS_ENDPOINT=${harness.nextGatewayEndpoint()}",
                )
        try {
            harness.database.whileStopped {
                readers += publicMarketDataWas(redisUrl, jdbcA, *inheritedTradingArgs)
                readers += publicMarketDataWas(redisUrl, jdbcB)
                assertTrue(wasUrl(readers[0]) != wasUrl(readers[1]))

                readers.forEachIndexed { index, was ->
                    assertTrue(was.getBeansOfType(DataSource::class.java).isEmpty())
                    assertTrue(was.getBeansOfType(Flyway::class.java).isEmpty())
                    val url = wasUrl(was)
                    val subscription = "cold-$index"
                    val socket = MarketDataSocketProbe(http, url, json)
                    sockets += socket
                    socket.subscribe(subscription)
                    assertWebSocketBook(http, url, socket, through = 2, askQuantity = 2, subscriptionId = subscription)
                    assertMarketDataStatus(socket, subscription, "candles", "unavailable")
                    assertEquals(503, getCandles(http, url, CandleInterval.ONE_MINUTE, 200).statusCode())
                    assertEquals(503, getLatestSettledTrade(http, url).statusCode())
                    assertPublicMarketDataRoutes(http, url, socket, seller)
                }

                readers[0].close()
                sockets[0].awaitDisconnect()
                sockets[0].close()
                val cancelled =
                    post(
                        http,
                        publisherUrl,
                        "/markets/BTC-USDT/orders/$seller/cancel",
                        """{"userId":"seller","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}""",
                    )
                assertEquals(202, cancelled.statusCode(), cancelled.body())
                assertWebSocketBook(http, wasUrl(readers[1]), sockets[1], through = 3, subscriptionId = "cold-1")

                readers[0] = publicMarketDataWas(redisUrl, jdbcA, *inheritedTradingArgs)
                val restartedUrl = wasUrl(readers[0])
                val restartedSocket = MarketDataSocketProbe(http, restartedUrl, json)
                sockets[0] = restartedSocket
                restartedSocket.subscribe("cold-0")
                val firstBook =
                    restartedSocket.receive("교체 WAS의 첫 정상 호가") {
                        it.path("topic").asString() == "orderBook" && it.path("state").asString() == "ready"
                    }
                assertEquals("cold-0", firstBook.path("subscriptionId").asString())
                assertEquals("3", firstBook.path("asOfMatchingResultSequence").asString())
                assertEquals(json.readTree("[]"), firstBook.path("asks"))
                awaitOrderBook(http, restartedUrl, through = 3)
                assertMarketDataStatus(restartedSocket, "cold-0", "candles", "unavailable")
            }

            readers.forEachIndexed { index, was ->
                val url = wasUrl(was)
                assertWebSocketCandles(http, url, sockets[index], through = 3, subscriptionId = "cold-$index")
                assertCachedLatestPrice(http, url, through = 3)
                val history = getCandles(http, url, CandleInterval.ONE_MINUTE, 200)
                assertEquals(200, history.statusCode(), history.body())
                val window = json.readTree(history.body())
                assertEquals(
                    Duration.ofMinutes(200),
                    Duration.between(Instant.parse(window.path("from").asString()), Instant.parse(window.path("to").asString())),
                )
                assertEquals(3, window.path("asOfSettlementResultSequence").intValue())
            }

            readers[0].close()
            sockets[0].awaitDisconnect()
            val urlB = wasUrl(readers[1])
            MarketDataSocketProbe(http, urlB, json).use { reconnected ->
                reconnected.subscribe("cold-reconnected")
                assertWebSocketBook(http, urlB, reconnected, through = 3, subscriptionId = "cold-reconnected")
                assertWebSocketCandles(http, urlB, reconnected, through = 3, subscriptionId = "cold-reconnected")
            }
            assertEquals(0, jdbcA.get(), "공개 시세 WAS A의 기동과 요청 과정에서 JDBC 연결 시도")
            assertEquals(0, jdbcB.get(), "공개 시세 WAS B의 기동과 요청 과정에서 JDBC 연결 시도")
        } finally {
            sockets.asReversed().forEach(MarketDataSocketProbe::close)
            readers.asReversed().forEach(ConfigurableApplicationContext::close)
        }
    }

    private fun assertPublicMarketDataRoutes(
        http: HttpClient,
        url: String,
        socket: MarketDataSocketProbe,
        orderId: String,
    ) {
        val privateGetPaths =
            listOf(
                "/api/trading/v3/orders?userId=seller",
                "/api/trading/v3/users/seller/balances/BTC",
                "/api/trading/v3/markets/BTC-USDT/orders/$orderId",
                "/api/admin/market-configurations",
            )
        for (path in privateGetPaths) {
            val request =
                HttpRequest
                    .newBuilder(URI.create(url + path))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build()
            assertEquals(404, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), path)
        }
        val order = post(http, url, "/markets/BTC-USDT/orders", orderBody("seller", "SELL", 1, sequence = 2))
        assertEquals(404, order.statusCode(), order.body())

        val unsupportedMarket = HttpRequest.newBuilder(URI.create("$url/api/trading/v3/markets/ETH-USDT/order-book")).GET().build()
        assertEquals(400, http.send(unsupportedMarket, HttpResponse.BodyHandlers.ofString()).statusCode())
        socket.send(
            """{"op":"replaceSubscription","subscriptionId":"other-market","marketId":"ETH-USDT","topics":["orderBook"]}""",
        )
        val rejected =
            socket.receive("허용하지 않은 마켓 구독 오류") {
                it.path("type").asString() == "error" && it.path("subscriptionId").asString() == "other-market"
            }
        assertEquals("invalidSubscription", rejected.path("code").asString())
    }

    private fun publicMarketDataWas(
        redisUrl: String,
        jdbcAttempts: AtomicInteger,
        vararg extraArgs: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(ExchangeCoreApplication::class.java)
            .guardMarketDataJdbc(jdbcAttempts) { true }
            .run(
                "--server.port=0",
                "--spring.main.banner-mode=off",
                "--logging.level.root=ERROR",
                "--exchange.market-data.delivery-only=true",
                "--exchange.market-data.redis-url=$redisUrl",
                "--exchange.order-query.funds-lineage-high=${lineage.high}",
                "--exchange.order-query.funds-lineage-low=${lineage.low}",
                "--exchange.order-query.supported-markets=BTC-USDT",
                *extraArgs,
            )

    @Test
    fun `공개 WAS는 잘못된 Redis 가격을 HTTP와 구독에 노출하지 않고 다음 정상 호가로 복구한다`() {
        MarketDataRedis().use { redis ->
            redis.start()
            val redisUrl = "redis://${redis.host}:${redis.getMappedPort(6379)}/0"
            val jdbcAttempts = AtomicInteger()
            val key = "exchange:market-data:v1:${lineage.high}:${lineage.low}:BTC-USDT"

            fun publish(
                channel: String,
                value: String,
            ) {
                val reply = redis.execInContainer("redis-cli", "SET", "$key:$channel", value)
                assertEquals("OK", reply.stdout.trim(), reply.stderr)
            }

            val book = """"code":"ORDER_BOOK_FOUND","marketId":"BTC-USDT","asOfMatchingResultSequence":42"""
            val ticker = """"code":"LATEST_SETTLED_TRADE","marketId":"BTC-USDT","asOfSettlementResultSequence":42"""
            publish("book", """{$book,"bids":[{"price":-1,"quantity":"1"}],"asks":[]}""")
            publish("ticker", """{$ticker,"trade":{"price":-1,"quantity":1,"settledAt":"2026-10-01T00:00:00Z"}}""")
            publicMarketDataWas(redisUrl, jdbcAttempts).use { context ->
                val url = wasUrl(context)
                HttpClient.newHttpClient().use { http ->
                    val request = HttpRequest.newBuilder(URI.create("$url/api/trading/v3/markets/BTC-USDT/order-book")).GET().build()
                    val orders = http.send(request, HttpResponse.BodyHandlers.ofString())
                    for (response in listOf(orders, getLatestSettledTrade(http, url))) {
                        assertEquals(503, response.statusCode(), response.body())
                        assertEquals("QUERY_INCONSISTENT", json.readTree(response.body()).path("code").asString())
                    }
                    MarketDataSocketProbe(http, url, json).use { socket ->
                        socket.subscribe("s1")
                        assertMarketDataStatus(socket, "s1", "orderBook", "inconsistent")
                        publish("book", """{$book,"bids":[],"asks":[{"price":100,"quantity":"2"}]}""")
                        assertWebSocketBook(http, url, socket, through = 42, askQuantity = 2)
                    }
                }
            }
            assertEquals(0, jdbcAttempts.get())
        }
    }

    @Test
    fun `Redis 시세는 만료된 지연 쓰기와 손상된 값에서 복구한다`() {
        MarketDataRedis().use { redis ->
            redis.start()
            val market = "BTC-USDT"
            val uri = "redis://${redis.host}:${redis.getMappedPort(6379)}/0"
            val namespace = OrderQueryNamespace(lineage, setOf(market, "SUI-USDT"))
            val book =
                PublicOrderBookQueryResult(
                    OrderQueryCode.ORDER_BOOK_FOUND,
                    marketId = market,
                    asOfMatchingResultSequence = 42L,
                    bids = emptyList(),
                    asks = emptyList(),
                )

            fun redisCommand(vararg arguments: String): String {
                val result = redis.execInContainer("redis-cli", *arguments)
                assertEquals(0, result.exitCode, result.stderr)
                return result.stdout.trim()
            }

            val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
            RedisMarketDataCache(uri, namespace, mapper).use { cache ->
                cache.writeBook(market, book, System.currentTimeMillis())
                assertEquals(book, cache.orderBook(market))
                val key = redisCommand("--scan").lineSequence().single()
                assertEquals("1", redisCommand("DEL", key))

                assertEquals("OK", redisCommand("CLIENT", "PAUSE", "8000", "WRITE"))
                try {
                    assertFailsWith<RedisCommandTimeoutException> {
                        cache.writeBook(market, book, System.currentTimeMillis())
                    }
                    Thread.sleep(3_100L)
                } finally {
                    assertEquals("OK", redisCommand("CLIENT", "UNPAUSE"))
                }
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
                do {
                    assertEquals(OrderQueryCode.QUERY_NOT_READY, cache.orderBook(market).code)
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25))
                } while (System.nanoTime() < deadline)

                for (corrupt in listOf("null", """{"code":"ORDER_FOUND"}""", """{"code":"ORDER_BOOK_FOUND","marketId":"BTC-USDT"}""")) {
                    assertEquals("OK", redisCommand("SET", key, corrupt))
                    assertEquals(OrderQueryCode.QUERY_INCONSISTENT, cache.orderBook(market).code)
                }

                val fresh = book.copy(asOfMatchingResultSequence = 43L)
                cache.writeBook(market, fresh, System.currentTimeMillis())
                assertEquals(fresh, cache.orderBook(market))
                assertRedisCandleWindows(redis, cache, mapper, market)
            }
        }
    }

    private fun assertRedisCandleWindows(
        redis: MarketDataRedis,
        cache: RedisMarketDataCache,
        mapper: JsonMapper,
        market: String,
    ) {
        val prefix = "exchange:market-data:v1:${lineage.high}:${lineage.low}"

        fun command(vararg arguments: String): String {
            val result = redis.execInContainer("redis-cli", *arguments)
            assertEquals(0, result.exitCode, result.stderr)
            return result.stdout.trim()
        }

        fun store(
            key: String,
            window: CandleQueryWindow,
        ) {
            assertEquals("OK", command("SET", key, mapper.writeValueAsString(window)))
        }

        fun calls(commandName: String): Int =
            command("INFO", "COMMANDSTATS")
                .lineSequence()
                .firstOrNull { it.startsWith("cmdstat_$commandName:") }
                ?.substringAfter("calls=")
                ?.substringBefore(',')
                ?.toInt() ?: 0

        val interval = CandleInterval.FIVE_MINUTES
        val to = Instant.parse("2024-03-01T00:00:00Z")
        val from = interval.shift(to, -200)
        val candles = List(200) { index -> Candle(interval.shift(from, index.toLong()), 100, 105, 99, 104, "3") }
        val result = CandleQueryResult(OrderQueryCode.CANDLES_FOUND, market, interval.code, 3, 4, candles)
        val window = CandleQueryWindow(from, to, result)
        val v1 = "$prefix:$market:candles:${interval.code}"
        val v2 = "$prefix:$market:candles:v2:${interval.code}"
        store(v1, window.copy(from = interval.shift(to, -60), result = result.copy(candles = candles.takeLast(60))))
        assertEquals(OrderQueryCode.QUERY_NOT_READY, cache.candles(market, interval, 60).result.code)
        // 테스트 값은 전체 범위를 검사하는 동안 만료되지 않게 직접 저장한다.
        store(v2, window)

        val otherMarket = "SUI-USDT"
        store("$prefix:$otherMarket:candles:v2:${interval.code}", window.copy(result = result.copy(marketId = otherMarket)))
        val otherInterval = CandleInterval.ONE_HOUR
        store(
            "$prefix:$market:candles:v2:${otherInterval.code}",
            CandleQueryWindow(
                otherInterval.shift(to, -200),
                to,
                result.copy(interval = otherInterval.code, candles = emptyList()),
            ),
        )
        val getsBefore = calls("get")
        val evalsBefore = calls("eval")
        val selected = cache.candles(market, interval, 200)
        // 한 Lua 요청으로 마켓 목록과 선택한 봉 한 건만 읽는다.
        assertEquals(evalsBefore + 1, calls("eval"))
        assertEquals(getsBefore + 2, calls("get"))
        assertEquals(window, selected)
        assertEquals(otherMarket, cache.candles(otherMarket, interval, 200).result.marketId)
        assertEquals(emptyList(), cache.candles(market, otherInterval, 200).result.candles)

        for (count in 1..200) {
            val read = cache.candles(market, interval, count)
            assertEquals(interval.shift(to, -count.toLong()), read.from, "count=$count")
            assertEquals(to, read.to)
            assertEquals(result.copy(candles = candles.takeLast(count)), read.result)
        }

        val malformed =
            listOf(
                window.copy(from = interval.shift(to, -60)),
                window.copy(result = result.copy(marketId = otherMarket)),
                window.copy(result = result.copy(interval = otherInterval.code)),
                window.copy(result = result.copy(sourceSettlementResultSequence = 2)),
                window.copy(
                    result = result.copy(code = OrderQueryCode.QUERY_CATCHING_UP, sourceSettlementResultSequence = 2, candles = null),
                ),
                window.copy(
                    from = interval.shift(to, -60),
                    result = result.copy(code = OrderQueryCode.QUERY_CATCHING_UP, candles = null),
                ),
                window.copy(result = CandleQueryResult(OrderQueryCode.QUERY_CATCHING_UP)),
                window.copy(result = CandleQueryResult(OrderQueryCode.QUERY_UNAVAILABLE, from = from, to = to)),
                window.copy(result = result.copy(candles = listOf(candles[1], candles[0]))),
                window.copy(result = result.copy(candles = listOf(candles[0], candles[0]))),
                window.copy(result = result.copy(candles = listOf(candles[0].copy(startedAt = to)))),
            )
        for (corrupt in malformed) {
            store(v2, corrupt)
            assertEquals(OrderQueryCode.QUERY_INCONSISTENT, cache.candles(market, interval, 200).result.code)
        }
        val nullCandle = mapper.writeValueAsString(window.copy(result = result.copy(candles = emptyList())))
        assertEquals("OK", command("SET", v2, nullCandle.replace("\"candles\":[]", "\"candles\":[null]")))
        assertEquals(OrderQueryCode.QUERY_INCONSISTENT, cache.candles(market, interval, 200).result.code)
        assertEquals("1", command("DEL", v2))
        assertEquals("1", command("LPUSH", v2, "다른 Redis 자료형"))
        assertEquals(OrderQueryCode.QUERY_INCONSISTENT, cache.candles(market, interval, 200).result.code)
    }

    private fun verifyCachedMarketData(
        harness: TradingHarness,
        http: HttpClient,
        redis: MarketDataRedis,
        redisUrl: String,
    ) {
        val cacheWriterArgs = arrayOf("--exchange.market-data.redis-url=$redisUrl", "--exchange.market-data.redis-publisher=true")
        val jdbcA = AtomicInteger()
        val jdbcB = AtomicInteger()
        val publisherCandleJdbc = AtomicInteger()
        archiveBalanceWas(
            harness,
            run = 0,
            orderBookEnabled = true,
            extraArgs = cacheWriterArgs,
            candleRequestJdbcAttempts = publisherCandleJdbc,
        ).use { publisher ->
            val orderUrl = wasUrl(publisher)
            publicMarketDataWas(redisUrl, jdbcA).use { wasA ->
                publicMarketDataWas(redisUrl, jdbcB).use { wasB ->
                    val urlA = wasUrl(wasA)
                    val urlB = wasUrl(wasB)
                    assertTrue(urlA != urlB)
                    MarketDataSocketProbe(http, urlA, json).use { socketA ->
                        socketA.subscribe("a")
                        MarketDataSocketProbe(http, urlB, json).use { socketB ->
                            socketB.subscribe("b")
                            val readers = listOf(Triple(urlA, socketA, "a"), Triple(urlB, socketB, "b"))
                            readers.forEach { (url, socket, id) ->
                                assertWebSocketBook(http, url, socket, through = 0, subscriptionId = id)
                            }
                            val jdbc = harness.database.jdbc()
                            insertOlderMinuteCandles(jdbc)
                            val seller = prepareLimitOrderBook(harness, http, orderUrl, "seller", "SELL", listOf(100L to 3L)).single()
                            withLockedQueryRow(
                                jdbc,
                                "select 1 from order_query.candle_progress where namespace = '41:42' and market_id = 'BTC-USDT' for update",
                            ) {
                                val buyer = post(http, orderUrl, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", 1))
                                assertEquals(202, buyer.statusCode(), buyer.body())
                                awaitQuery(harness, http, orderUrl, seller, "PARTIALLY_FILLED", 1, 2, 0)
                                assertLaggingCandleHistory(http, urlA, urlB)
                            }
                            readers.forEach { (url, socket, id) ->
                                assertWebSocketBook(http, url, socket, through = 2, askQuantity = 2, subscriptionId = id)
                                assertWebSocketCandles(http, url, socket, through = 2, subscriptionId = id, includesHistory = true)
                                assertCachedLatestPrice(http, url, through = 2)
                            }
                            val projection = publisher.getBean(PostgresCandleProjection::class.java)
                            assertPublishedCandleHistory(http, projection, urlA, urlB)
                            assertCandleHistory(http, projection, orderUrl, CandleInterval.ONE_MINUTE, 200)

                            harness.database.whilePaused {
                                readers.forEach { (url, socket, id) ->
                                    assertMarketDataStatus(socket, id, "candles", "unavailable")
                                    assertEquals(503, getCandles(http, url, CandleInterval.ONE_MINUTE, 200).statusCode())
                                }
                                val cancel =
                                    post(
                                        http,
                                        orderUrl,
                                        "/markets/BTC-USDT/orders/$seller/cancel",
                                        """{"userId":"seller","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}""",
                                    )
                                assertEquals(202, cancel.statusCode(), cancel.body())
                                readers.forEach { (url, socket, id) ->
                                    assertWebSocketBook(http, url, socket, through = 3, subscriptionId = id)
                                }
                            }
                            readers.forEach { (url, socket, id) ->
                                assertWebSocketCandles(http, url, socket, through = 3, subscriptionId = id, includesHistory = true)
                                assertCandleHistory(http, projection, url, CandleInterval.ONE_MINUTE, 200)
                            }

                            val redisId = redis.containerId
                            redis.dockerClient.pauseContainerCmd(redisId).exec()
                            try {
                                readers.forEach { (url, socket, id) ->
                                    assertMarketDataStatus(socket, id, "orderBook", "unavailable")
                                    assertMarketDataStatus(socket, id, "candles", "unavailable")
                                    assertEquals(503, getCandles(http, url, CandleInterval.ONE_MINUTE, 200).statusCode())
                                }
                                val submitted =
                                    post(http, orderUrl, "/markets/BTC-USDT/orders", orderBody("seller", "SELL", 1, sequence = 3))
                                assertEquals(202, submitted.statusCode(), submitted.body())
                                val orderId = json.readTree(submitted.body()).path("orderId").asString()
                                awaitQuery(harness, http, orderUrl, orderId, "RESTING", 0, 1, 0)
                                publisher.close()
                            } finally {
                                redis.dockerClient.unpauseContainerCmd(redisId).exec()
                            }
                            redis.dockerClient.restartContainerCmd(redisId).exec()
                            await("Redis가 빈 캐시로 다시 기동한다") {
                                val size = redis.execInContainer("redis-cli", "DBSIZE")
                                size.exitCode == 0 && size.stdout.trim() == "0"
                            }
                            assertEquals(setOf(URI.create(redisUrl).port), redis.livePorts())
                            val catalogRequest =
                                HttpRequest
                                    .newBuilder(
                                        URI.create("$urlB/api/trading/v3/markets"),
                                    ).timeout(Duration.ofSeconds(3))
                                    .GET()
                                    .build()
                            await("공개 WAS B가 재기동한 Redis에 연결해 빈 목록을 읽는다") {
                                val catalog = http.send(catalogRequest, HttpResponse.BodyHandlers.ofString())
                                catalog.statusCode() == 503 && json.readTree(catalog.body()).path("code").asString() == "QUERY_NOT_READY"
                            }
                            MarketDataSocketProbe(http, urlB, json).use { cold ->
                                cold.subscribe("cold-b")
                                assertMarketDataStatus(cold, "cold-b", "orderBook", "notReady")
                                assertMarketDataStatus(cold, "cold-b", "candles", "notReady")
                            }
                            assertEquals(503, getCandles(http, urlB, CandleInterval.ONE_MINUTE, 200).statusCode())
                            assertCachedCandleBounds(http, urlB, wasB.getBean(RedisMarketDataCache::class.java))

                            archiveBalanceWas(
                                harness,
                                run = 3,
                                orderBookEnabled = true,
                                extraArgs = cacheWriterArgs,
                                candleRequestJdbcAttempts = publisherCandleJdbc,
                            ).use { recoveredPublisher ->
                                val recoveredProjection = recoveredPublisher.getBean(PostgresCandleProjection::class.java)
                                readers.forEach { (url, socket, id) ->
                                    assertWebSocketBook(http, url, socket, through = 4, askQuantity = 1, subscriptionId = id)
                                    assertWebSocketCandles(http, url, socket, through = 4, subscriptionId = id, includesHistory = true)
                                    assertCachedLatestPrice(http, url, through = 4)
                                    assertCandleHistory(http, recoveredProjection, url, CandleInterval.ONE_MINUTE, 200)
                                }
                                socketB.close()
                                wasA.close()
                                socketA.awaitDisconnect()
                                MarketDataSocketProbe(http, urlB, json).use { reconnected ->
                                    val id = "reconnected-b"
                                    reconnected.subscribe(id)
                                    assertWebSocketBook(http, urlB, reconnected, through = 4, askQuantity = 1, subscriptionId = id)
                                    assertWebSocketCandles(
                                        http,
                                        urlB,
                                        reconnected,
                                        through = 4,
                                        subscriptionId = id,
                                        includesHistory = true,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(0, jdbcA.get(), "공개 시세 WAS A의 JDBC 연결 시도")
        assertEquals(0, jdbcB.get(), "공개 시세 WAS B의 JDBC 연결 시도")
        assertEquals(0, publisherCandleJdbc.get(), "공급 WAS의 차트 GET JDBC 연결 시도")
    }

    private fun insertOlderMinuteCandles(jdbc: JdbcTemplate) {
        await("1분봉 과거 데이터의 집계 진행 행이 준비된다") {
            jdbc.queryForObject(
                "select count(*) from order_query.candle_progress where namespace = '41:42' and market_id = 'BTC-USDT'",
                Int::class.java,
            ) == 1
        }
        val inserted =
            jdbc.update(
                """
                insert into order_query.candle(
                    namespace, market_id, interval_code, bucket_start, open, high, low, close, volume,
                    first_occurred_at, first_engine_sequence, last_occurred_at, last_engine_sequence
                )
                select '41:42', 'BTC-USDT', '1m', bucket, 101, 105, 99, 104, 3, bucket, 1, bucket, 2
                from generate_series(55, 124) as age
                cross join lateral (select date_trunc('minute', current_timestamp) - age * interval '1 minute' as bucket) buckets
                """.trimIndent(),
            )
        assertEquals(70, inserted)
    }

    private fun assertLaggingCandleHistory(
        http: HttpClient,
        vararg urls: String,
    ) {
        for (url in urls) {
            await("집계가 잠긴 동안 차트에 정산 순번 2가 반영 대기로 표시된다") {
                val response = getCandles(http, url, CandleInterval.ONE_MINUTE, 200)
                val body = json.readTree(response.body())
                if (response.statusCode() != 200 || body.path("sourceSettlementResultSequence").longValue() != 2L) return@await false
                assertEquals("CANDLES_FOUND", body.path("code").asString())
                assertTrue(body.path("asOfSettlementResultSequence").longValue() in 0L..1L)
                val candles = body.path("candles").values()
                assertEquals(70, candles.size)
                assertTrue(candles.all { it.path("open").longValue() == 101L })
                true
            }
        }
    }

    private fun assertPublishedCandleHistory(
        http: HttpClient,
        projection: PostgresCandleProjection,
        vararg urls: String,
    ) {
        for (url in urls) {
            for (interval in CandleInterval.entries) {
                for (count in listOf(1, 60, 61, 200)) {
                    assertCandleHistory(http, projection, url, interval, count)
                }
            }
            assertEquals(400, getCandles(http, url, CandleInterval.ONE_MINUTE, 201).statusCode())
        }
    }

    private fun assertCandleHistory(
        http: HttpClient,
        projection: PostgresCandleProjection,
        url: String,
        interval: CandleInterval,
        count: Int,
    ) {
        val response = getCandles(http, url, interval, count)
        assertEquals(200, response.statusCode(), "${interval.code} count=$count: ${response.body()}")
        val body = json.readTree(response.body())
        assertEquals("CANDLES_FOUND", body.path("code").asString())
        assertEquals("BTC-USDT", body.path("marketId").asString())
        assertEquals(interval.code, body.path("interval").asString())
        val from = Instant.parse(body.path("from").asString())
        val to = Instant.parse(body.path("to").asString())
        assertEquals(interval.shift(to, -count.toLong()), from)
        // Redis가 게시한 시간 창을 사용하면 GET 사이 UTC 경계가 이동해도 동일한 봉을 비교한다.
        val stored = projection.read("BTC-USDT", interval, from, to, count)
        assertEquals(stored.asOfSettlementResultSequence, body.path("asOfSettlementResultSequence").longValue())
        assertEquals(stored.sourceSettlementResultSequence, body.path("sourceSettlementResultSequence").longValue())
        val candles =
            body.path("candles").values().map {
                Candle(
                    Instant.parse(it.path("startedAt").asString()),
                    it.path("open").longValue(),
                    it.path("high").longValue(),
                    it.path("low").longValue(),
                    it.path("close").longValue(),
                    it.path("volume").asString(),
                )
            }
        assertEquals(stored.candles, candles)
        if (interval == CandleInterval.ONE_MINUTE && count == 61) {
            assertEquals(from, candles.first().startedAt)
        }
        if (interval == CandleInterval.ONE_MINUTE && count == 200) {
            assertTrue(candles.size > 60, "실제 과거 봉이 60개를 넘는다")
        }
    }

    private fun getCandles(
        http: HttpClient,
        url: String,
        interval: CandleInterval,
        count: Int,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3/markets/BTC-USDT/candles?interval=${interval.code}&count=$count"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun assertCachedCandleBounds(
        http: HttpClient,
        url: String,
        cache: RedisMarketDataCache,
    ) {
        val market = "BTC-USDT"
        val interval = CandleInterval.FIVE_MINUTES
        val from = Instant.parse("2023-12-31T20:20:00Z")
        val firstCandle = Instant.parse("2023-12-31T20:25:00Z")
        val boundaryCandle = Instant.parse("2024-01-01T07:55:00Z")
        val recentSixtyFrom = Instant.parse("2024-01-01T08:00:00Z")
        val trimmedFrom = Instant.parse("2024-01-01T12:45:00Z")
        val lastCandle = Instant.parse("2024-01-01T12:50:00Z")
        val to = Instant.parse("2024-01-01T13:00:00Z")
        val window =
            CandleQueryWindow(
                from,
                to,
                CandleQueryResult(
                    OrderQueryCode.CANDLES_FOUND,
                    marketId = market,
                    interval = interval.code,
                    asOfSettlementResultSequence = 3L,
                    sourceSettlementResultSequence = 3L,
                    candles =
                        listOf(
                            Candle(firstCandle, 100, 100, 100, 100, "1"),
                            Candle(boundaryCandle, 100, 105, 100, 105, "3"),
                            Candle(lastCandle, 101, 101, 101, 101, "2"),
                        ),
                ),
            )

        val cases =
            listOf(
                Triple(200, from, listOf(firstCandle, boundaryCandle, lastCandle)),
                Triple(61, boundaryCandle, listOf(boundaryCandle, lastCandle)),
                Triple(60, recentSixtyFrom, listOf(lastCandle)),
                Triple(3, trimmedFrom, listOf(lastCandle)),
            )
        for ((count, expectedFrom, expectedStarts) in cases) {
            cache.writeCandles(market, interval, window, System.currentTimeMillis())
            val response = getCandles(http, url, interval, count)
            assertEquals(200, response.statusCode(), response.body())
            val body = json.readTree(response.body())
            assertEquals("CANDLES_FOUND", body.path("code").asString())
            assertEquals(expectedFrom.toString(), body.path("from").asString())
            assertEquals(to.toString(), body.path("to").asString())
            val candleStarts = body.path("candles").values().map { it.path("startedAt").asString() }
            assertEquals(expectedStarts.map(Instant::toString), candleStarts)
        }
    }

    private fun assertCachedLatestPrice(
        http: HttpClient,
        url: String,
        through: Long,
    ) {
        await("Redis 최근 체결가 순번 $through") {
            val response = getLatestSettledTrade(http, url)
            val trade = json.readTree(response.body())
            response.statusCode() == 200 &&
                trade.path("code").asString() == "LATEST_SETTLED_TRADE" &&
                trade.path("asOfSettlementResultSequence").longValue() == through &&
                trade.path("trade").path("price").longValue() == 100L
        }
    }

    private fun assertMarketDataStatus(
        socket: MarketDataSocketProbe,
        id: String,
        topic: String,
        state: String,
    ) {
        socket.receive("$id $topic $state") {
            it.path("type").asString() == "status" && it.path("subscriptionId").asString() == id &&
                it.path("topic").asString() == topic && it.path("state").asString() == state
        }
    }

    private class MarketDataRedis : GenericContainer<MarketDataRedis>("redis:7.4-alpine") {
        init {
            // Docker allocates a different host port for a dynamic binding on restart.
            val hostPort = ServerSocket(0).use { it.localPort }
            addFixedExposedPort(hostPort, 6379)
            withCommand("redis-server", "--save", "", "--appendonly", "no")
        }

        fun livePorts(): Set<Int> =
            dockerClient
                .inspectContainerCmd(containerId)
                .exec()
                .networkSettings.ports.bindings[ExposedPort.tcp(6379)]
                .orEmpty()
                .map { it.hostPortSpec.toInt() }
                .toSet()
    }

    @Test
    fun `공개 시세 WebSocket 비교 부하에서 정산과 활성 주기 공유 조회를 측정한다`() {
        withTradingNodes(archiveQuery = true, sellerOpeningAmount = 100, buyerOpeningAmount = 10_000) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    prepareLimitOrderBook(harness, http, url, "seller", "SELL", listOf(100L to 100L), buyerOpeningAmount = 10_000)
                    val candleReads = AtomicInteger()
                    val candleQuery = was.getBean(CandleQueryUseCase::class.java) as Advised
                    candleQuery.addAdvice(
                        MethodInterceptor { invocation ->
                            if (invocation.method.name == "get") candleReads.incrementAndGet()
                            invocation.proceed()
                        },
                    )

                    val submittedAt = ConcurrentHashMap<Long, Long>()
                    val observedBooks = ConcurrentHashMap<Long, Long>()
                    val observedCandles = ConcurrentHashMap<Long, Long>()
                    var buyerSequence = 0L

                    fun acknowledgeReceipts() {
                        val acknowledged =
                            post(
                                http,
                                url,
                                "/channels/0/ack",
                                """{"userId":"buyer","epoch":1,"through":$buyerSequence}""",
                            )
                        assertEquals(200, acknowledged.statusCode(), acknowledged.body())
                        assertEquals(buyerSequence, json.readTree(acknowledged.body()).path("retiredThrough").longValue())
                    }

                    fun window(
                        name: String,
                        count: Int,
                        client: MarketDataSocketProbe? = null,
                    ) {
                        val readsBefore = candleReads.get()
                        val started = System.nanoTime()
                        val accepted = ArrayList<Long>(count)
                        val settled = ArrayList<Long>(count)
                        val first = buyerSequence + 2
                        repeat(count) { index ->
                            val scheduledAt = started + TimeUnit.MILLISECONDS.toNanos(100L * index)
                            while (System.nanoTime() < scheduledAt) LockSupport.parkNanos(scheduledAt - System.nanoTime())
                            val input = ++buyerSequence
                            val resultSequence = input + 1
                            val sentAt = System.nanoTime()
                            submittedAt[resultSequence] = sentAt
                            val order = post(http, url, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", 1, sequence = input))
                            accepted.add(System.nanoTime() - sentAt)
                            assertEquals(202, order.statusCode(), order.body())
                            await("시세 부하의 정산 순번 $resultSequence") {
                                harness.fundsSnapshot
                                    .get()
                                    ?.results
                                    ?.streams
                                    ?.single()
                                    ?.resultThrough == resultSequence
                            }
                            settled.add(System.nanoTime() - sentAt)
                            if (count > 10 && index == 9) acknowledgeReceipts()
                        }
                        val settlementElapsed = System.nanoTime() - started
                        val last = buyerSequence + 1
                        client?.receive("부하 종료 호가") { it.path("asOfMatchingResultSequence").asLong(-1) == last }
                        client?.receive("부하 종료 봉") { it.path("asOfSettlementResultSequence").asLong(-1) == last }
                        val lookupElapsed = System.nanoTime() - started
                        val reads = candleReads.get() - readsBefore
                        if (client == null) {
                            assertEquals(0, reads)
                        } else {
                            assertTrue(reads in 1..(TimeUnit.NANOSECONDS.toMillis(lookupElapsed) / 500L + 2L))
                        }
                        val books = observedBooks.filterKeys { it in first..last }.values.toList()
                        val candles = observedCandles.filterKeys { it in first..last }.values.toList()
                        println(
                            "MARKET_DATA_PROBE $name settlements=$count tps=${count * 1e9 / settlementElapsed} " +
                                "accept_ms=${marketDataLatency(accepted)} settle_ms=${marketDataLatency(settled)} " +
                                "book_ms=${marketDataLatency(books)} candle_ms=${marketDataLatency(candles)} " +
                                "candle_reads=$reads window_ms=${TimeUnit.NANOSECONDS.toMillis(lookupElapsed)}",
                        )
                        acknowledgeReceipts()
                    }

                    window("warmup", 10)
                    window("0", 20)
                    val sockets = mutableListOf<MarketDataSocketProbe>()
                    try {
                        val observer =
                            MarketDataSocketProbe(http, url, json, observe = { frame ->
                                val now = System.nanoTime()
                                val matching = frame.path("asOfMatchingResultSequence").asLong(-1)
                                submittedAt[matching]?.let { observedBooks.putIfAbsent(matching, now - it) }
                                val settlement = frame.path("asOfSettlementResultSequence").asLong(-1)
                                submittedAt[settlement]?.let { observedCandles.putIfAbsent(settlement, now - it) }
                            })
                        sockets.add(observer)
                        observer.subscribe("observer")
                        window("1", 20, observer)

                        repeat(99) { index ->
                            val client = MarketDataSocketProbe(http, url, json)
                            sockets.add(client)
                            client.subscribe("normal-$index")
                        }
                        val slow = MarketDataSocketProbe(http, url, json, receiveFrames = false)
                        sockets.add(slow)
                        slow.send(
                            """{"op":"replaceSubscription","subscriptionId":"slow","marketId":"BTC-USDT","topics":["orderBook","candles"],"interval":"1m"}""",
                        )
                        window("100+1", 20, observer)
                        val last = buyerSequence + 1
                        sockets.subList(1, 100).forEach { client ->
                            client.receive("부하 종료 정상 연결의 호가") {
                                it.path("asOfMatchingResultSequence").asLong(-1) == last
                            }
                        }
                    } finally {
                        sockets.asReversed().forEach(MarketDataSocketProbe::close)
                    }
                }
            }
        }
    }

    private fun marketDataLatency(values: List<Long>): String {
        val sorted = values.sorted()
        if (sorted.isEmpty()) return "n/a"

        fun percentile(percent: Int): Long = sorted[(sorted.size * percent + 99) / 100 - 1]
        return "${percentile(95) / 1e6}/${percentile(99) / 1e6}(n=${sorted.size})"
    }

    private fun assertWebSocketBook(
        http: HttpClient,
        url: String,
        socket: MarketDataSocketProbe,
        through: Long,
        askQuantity: Long? = null,
        subscriptionId: String = "s1",
    ) {
        val ws =
            socket.receive("호가 순번 $through") {
                it.path("topic").asString() == "orderBook" &&
                    it.path("asOfMatchingResultSequence").asString() == through.toString()
            }
        assertEquals(subscriptionId, ws.path("subscriptionId").asString())
        assertEquals("ready", ws.path("state").asString())
        assertTrue(ws.path("asOfMatchingResultSequence").isString)
        awaitOrderBook(http, url, through, askQuantity = askQuantity)
        assertEquals(json.readTree("[]"), ws.path("bids"))
        if (askQuantity == null) {
            assertEquals(json.readTree("[]"), ws.path("asks"))
        } else {
            assertEquals(json.readTree("""[{"price":"100","quantity":"$askQuantity"}]"""), ws.path("asks"))
        }
    }

    private fun assertWebSocketCandles(
        http: HttpClient,
        url: String,
        socket: MarketDataSocketProbe,
        through: Long,
        subscriptionId: String = "s1",
        includesHistory: Boolean = false,
    ) {
        val ws =
            socket.receive("정산 순번 $through 봉") {
                it.path("topic").asString() == "candles" && it.path("state").asString() == "ready" &&
                    it.path("asOfSettlementResultSequence").asString() == through.toString()
            }
        assertEquals(subscriptionId, ws.path("subscriptionId").asString())
        assertTrue(ws.path("sourceSettlementResultSequence").isString)
        val from = Instant.parse(ws.path("from").asString())
        val to = Instant.parse(ws.path("to").asString())
        assertEquals(Duration.ofMinutes(60), Duration.between(from, to))
        val candles = ws.path("candles")
        assertTrue(candles.all { Instant.parse(it.path("startedAt").asString()) in from..<to })
        val candle =
            if (includesHistory) {
                candles.last()
            } else {
                assertCommittedChart(http, url, through, volume = 1, closingPrice = 100)
                candles.single()
            }
        for (field in listOf("open", "high", "low", "close")) {
            assertTrue(candle.path(field).isString)
            assertEquals("100", candle.path(field).asString())
        }
        assertTrue(candle.path("volume").isString)
        assertEquals("1", candle.path("volume").asString())
    }

    @Test
    fun `시장가 매수는 수수료 포함 예산과 반환을 HTTP에서 확인하고 같은 기록으로 복원한다`() {
        val protectedMarket =
            MarketDefinition(
                MarketId("BTC-USDT"),
                AssetId("BTC"),
                AssetId("USDT"),
                0,
                marketOrderProtectionBps = 1_000,
            )
        withTradingNodes(archiveQuery = true, sourceRestart = true, market = protectedMarket, takerFeeRate = FeeRate(10_000)) { harness ->
            val http = HttpClient.newHttpClient()
            http.use {
                var marketOrderId = ""
                var ledgerBeforeRestart = emptyList<Map<String, Any?>>()
                val request = marketOrderBody("buyer", "BUY", quoteBudget = 300)
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    awaitBalance(http, url, "USDT", sequence = 2, available = 1_000, reserved = 0)
                    for (user in listOf("buyer", "seller")) {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                    }
                    val makerIds = mutableListOf<String>()
                    for ((index, price) in listOf(100L, 110L).withIndex()) {
                        val response =
                            post(
                                http,
                                url,
                                "/markets/BTC-USDT/orders",
                                orderBody(
                                    "seller",
                                    "SELL",
                                    1,
                                    price = price,
                                    sequence =
                                        index + 1L,
                                ),
                            )
                        assertEquals(202, response.statusCode(), response.body())
                        val id = json.readTree(response.body()).path("orderId").asString()
                        makerIds.add(id)
                        awaitQuery(harness, http, url, id, "RESTING", 0, 1, 0)
                    }
                    harness.settlementGate.paused.set(true)
                    try {
                        val accepted = post(http, url, "/markets/BTC-USDT/orders", request)
                        assertEquals(202, accepted.statusCode(), accepted.body())
                        marketOrderId = json.readTree(accepted.body()).path("orderId").asString()
                        val pending = awaitMarketOrder(http, url, marketOrderId, "PENDING", filled = 2)
                        assertEquals("NO_LIQUIDITY", pending.path("terminationReason").asString())
                        assertEquals(300L, pending.path("quoteBudget").longValue())
                        assertEquals(210L, pending.path("executedQuoteAmount").longValue())
                        assertEquals(88L, pending.path("unusedQuoteBudget").longValue())
                        assertFalse(pending.hasNonNull("actualFee"))
                        assertFalse(pending.hasNonNull("releasedAmount"))
                        assertFalse(pending.hasNonNull("price"))
                        assertFalse(pending.hasNonNull("initialQuantity"))
                        awaitBalance(http, url, "USDT", sequence = 5, available = 700, reserved = 300)
                        takeSnapshot(harness.fundsNode, harness.funds)
                        takeSnapshot(harness.matchingNode, harness.funds)
                    } finally {
                        harness.settlementGate.paused.set(false)
                    }
                    val completed = awaitMarketOrder(http, url, marketOrderId, "APPLIED", filled = 2)
                    assertEquals(2L, completed.path("actualFee").longValue())
                    assertEquals(88L, completed.path("releasedAmount").longValue())
                    awaitBalance(http, url, "USDT", sequence = 6, available = 788, reserved = 0)
                    awaitBalance(http, url, "BTC", sequence = 6, available = 2, reserved = 0)
                    awaitBalance(http, url, "BTC", sequence = 6, available = 1, reserved = 0, userId = "seller")
                    awaitBalance(http, url, "USDT", sequence = 6, available = 210, reserved = 0, userId = "seller")
                    val fills = readOrderFills(http, url, marketOrderId).fills
                    assertEquals(listOf(100L, 110L), fills.map { fill -> fill.price })
                    assertEquals(listOf(1L, 1L), fills.map { fill -> fill.quantity })
                    assertTrue(fills.all { fill -> fill.settlementStatus == "COMPLETED" })
                    for ((index, maker) in makerIds.withIndex()) {
                        assertEquals(fills[index].tradeId, readOrderFills(http, url, maker).fills.single().tradeId)
                    }
                    awaitOrderBook(http, url, through = 3)
                    val latest = getLatestSettledTrade(http, url)
                    assertEquals(200, latest.statusCode(), latest.body())
                    assertEquals(
                        110L,
                        json
                            .readTree(latest.body())
                            .path("trade")
                            .path("price")
                            .longValue(),
                    )
                    assertEquals(
                        1L,
                        json
                            .readTree(latest.body())
                            .path("trade")
                            .path("quantity")
                            .longValue(),
                    )
                    assertCommittedChart(http, url, through = 3, volume = 2, closingPrice = 110)
                    ledgerBeforeRestart = storedLedgerRows(harness)
                    val transactions =
                        ledgerBeforeRestart.flatMap { row ->
                            readRecoveryTransactions(row.getValue("transactions") as String)
                        }
                    assertEquals(2, transactions.count { transaction -> transaction.transactionType == LedgerTransactionType.SETTLEMENT })
                    assertEquals(1, transactions.count { transaction -> transaction.sourceEventId.startsWith("MARKET_ORDER_TERMINATED:") })
                    val repeated = post(http, url, "/markets/BTC-USDT/orders", request)
                    assertEquals(202, repeated.statusCode(), repeated.body())
                    assertEquals(marketOrderId, json.readTree(repeated.body()).path("orderId").asString())
                    val conflict =
                        post(http, url, "/markets/BTC-USDT/orders", request.replace("\"quoteBudget\":300", "\"quoteBudget\":301"))
                    assertEquals(409, conflict.statusCode(), conflict.body())
                }
                harness.funds.close()
                harness.fundsNode.close()
                harness.matchingNode.close()
                withRestartedTradingNodes(harness, expectedResultThrough = 3) {
                    // 같은 토큰을 보내기 전에 스냅샷과 후속 로그 자체로 복원된 금융 효과를 확인한다.
                    val restored = checkNotNull(harness.fundsSnapshot.get())
                    assertTrue(Balance(UserId("buyer"), AssetId("USDT"), Amount(788), Amount.ZERO) in restored.financial.balances)
                    assertTrue(restored.financial.liveOrders.isEmpty())
                    assertEquals(BigInteger.valueOf(2), restored.financial.feeRevenueByAsset[AssetId("USDT")])
                    archiveBalanceWas(harness, run = 1, orderBookEnabled = true).use { was ->
                        val url = wasUrl(was)
                        awaitMarketOrder(http, url, marketOrderId, "APPLIED", filled = 2)
                        awaitBalance(http, url, "USDT", sequence = 6, available = 788, reserved = 0)
                        assertEquals(ledgerBeforeRestart, storedLedgerRows(harness))
                        val repeated = post(http, url, "/markets/BTC-USDT/orders", request)
                        assertEquals(202, repeated.statusCode(), repeated.body())
                        assertEquals(marketOrderId, json.readTree(repeated.body()).path("orderId").asString())
                        awaitMarketOrder(http, url, marketOrderId, "APPLIED", filled = 2)
                        assertEquals(ledgerBeforeRestart, storedLedgerRows(harness))
                        awaitOrderBook(http, url, through = 3)
                        assertCommittedChart(http, url, through = 3, volume = 2, closingPrice = 110)
                    }
                }
            }
        }
    }

    @Test
    fun `시장가 매도는 가격 보호 밖 호가를 남기고 잔량을 한 번 반환한다`() {
        val protectedMarket =
            MarketDefinition(
                MarketId("BTC-USDT"),
                AssetId("BTC"),
                AssetId("USDT"),
                0,
                marketOrderProtectionBps = 1_000,
            )
        withTradingNodes(archiveQuery = true, market = protectedMarket) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    awaitBalance(http, url, "USDT", sequence = 2, available = 1_000, reserved = 0)
                    for (user in listOf("buyer", "seller")) {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                    }
                    val makers = mutableListOf<String>()
                    for ((index, price) in listOf(100L, 90L, 89L).withIndex()) {
                        val response =
                            post(
                                http,
                                url,
                                "/markets/BTC-USDT/orders",
                                orderBody(
                                    "buyer",
                                    "BUY",
                                    1,
                                    price = price,
                                    sequence =
                                        index + 1L,
                                ),
                            )
                        assertEquals(202, response.statusCode(), response.body())
                        val id = json.readTree(response.body()).path("orderId").asString()
                        makers.add(id)
                        awaitQuery(harness, http, url, id, "RESTING", 0, 1, 0)
                    }
                    val request = marketOrderBody("seller", "SELL", quantity = 3)
                    val accepted = post(http, url, "/markets/BTC-USDT/orders", request)
                    assertEquals(202, accepted.statusCode(), accepted.body())
                    val id = json.readTree(accepted.body()).path("orderId").asString()
                    val result = awaitMarketOrder(http, url, id, "APPLIED", filled = 2)
                    assertEquals("PRICE_PROTECTION", result.path("terminationReason").asString())
                    assertEquals(100L, result.path("referencePrice").longValue())
                    assertEquals(190L, result.path("executedQuoteAmount").longValue())
                    assertEquals(1L, result.path("releasedAmount").longValue())
                    awaitBalance(http, url, "BTC", sequence = 7, available = 1, reserved = 0, userId = "seller")
                    awaitBalance(http, url, "USDT", sequence = 7, available = 190, reserved = 0, userId = "seller")
                    awaitQuery(harness, http, url, makers.last(), "RESTING", 0, 1, 0)
                    val before = storedLedgerRows(harness)
                    val repeated = post(http, url, "/markets/BTC-USDT/orders", request)
                    assertEquals(202, repeated.statusCode(), repeated.body())
                    assertEquals(id, json.readTree(repeated.body()).path("orderId").asString())
                    awaitMarketOrder(http, url, id, "APPLIED", filled = 2)
                    assertEquals(before, storedLedgerRows(harness))
                }
            }
        }
    }

    @Test
    fun `지정가 IOC 매수는 매칭 뒤 재시작해도 남은 예약을 한 번만 반환한다`() {
        withTradingNodes(archiveQuery = true, sourceRestart = true, takerFeeRate = FeeRate(10_000)) { harness ->
            HttpClient.newHttpClient().use { http ->
                val orderPath = "/markets/BTC-USDT/orders"
                val request = orderBody("buyer", "BUY", quantity = 3, timeInForce = TimeInForce.IOC)
                try {
                    val (orderId, tradeId) =
                        archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                            val url = wasUrl(was)
                            val (filledMaker, outsideMaker) =
                                prepareLimitOrderBook(
                                    harness,
                                    http,
                                    url,
                                    makerUser = "seller",
                                    makerSide = "SELL",
                                    levels = listOf(100L to 1L, 110L to 2L),
                                )
                            harness.settlementGate.paused.set(true)
                            val response = post(http, url, orderPath, request)
                            assertEquals(202, response.statusCode(), response.body())
                            val orderId = json.readTree(response.body()).path("orderId").asString()
                            awaitLimitIocOrder(http, url, orderId, "PENDING")
                            awaitBalance(http, url, "USDT", sequence = 5, available = 697, reserved = 303)
                            awaitQuery(harness, http, url, outsideMaker, "RESTING", filled = 0, remaining = 2, cancelled = 0)
                            awaitOrderBook(http, url, through = 3, askQuantity = 2, askPrice = 110)
                            val fill = readOrderFills(http, url, orderId).fills.single()
                            assertEquals(HttpOrderFill(fill.tradeId, 100, 1, "TAKER", "PENDING"), fill)
                            assertEquals(fill.tradeId, readOrderFills(http, url, filledMaker).fills.single().tradeId)

                            takeSnapshot(harness.fundsNode, harness.funds)
                            takeSnapshot(harness.matchingNode, harness.funds)
                            orderId to fill.tradeId
                        }

                    // 매칭은 확정됐지만 정산을 받기 전의 두 노드를 같은 저장소로 재시작한다.
                    harness.funds.close()
                    harness.fundsNode.close()
                    harness.matchingNode.close()
                    withRestartedTradingNodes(harness, expectedResultThrough = 2) {
                        val restoredFunds = checkNotNull(harness.fundsSnapshot.get()).financial
                        val pendingBalance = Balance(UserId("buyer"), AssetId("USDT"), Amount(697), Amount(303))
                        assertTrue(pendingBalance in restoredFunds.balances)
                        assertTrue(restoredFunds.liveOrders.any { it.reservation.orderId.value == orderId })
                        archiveBalanceWas(harness, run = 1, orderBookEnabled = true).use { was ->
                            val url = wasUrl(was)
                            awaitLimitIocOrder(http, url, orderId, "PENDING")
                            awaitBalance(http, url, "USDT", sequence = 5, available = 697, reserved = 303)
                            val beforeSettlement = storedLedgerRows(harness)
                            val repeatedPending = post(http, url, orderPath, request)
                            assertEquals(202, repeatedPending.statusCode(), repeatedPending.body())
                            assertEquals(orderId, json.readTree(repeatedPending.body()).path("orderId").asString())
                            assertEquals(beforeSettlement, storedLedgerRows(harness))

                            harness.settlementGate.paused.set(false)
                            awaitLimitIocOrder(http, url, orderId, "APPLIED")
                            awaitBalance(http, url, "USDT", sequence = 6, available = 899, reserved = 0)
                            awaitBalance(http, url, "BTC", sequence = 6, available = 1, reserved = 0)
                            val fill = readOrderFills(http, url, orderId).fills.single()
                            assertEquals(HttpOrderFill(tradeId, 100, 1, "TAKER", "COMPLETED", usdtFee(1)), fill)
                            val committedLedger = storedLedgerRows(harness)
                            assertPartialFillRelease(committedLedger, user = "buyer", asset = "USDT", amount = 202)

                            val repeated = post(http, url, orderPath, request)
                            assertEquals(202, repeated.statusCode(), repeated.body())
                            assertEquals(orderId, json.readTree(repeated.body()).path("orderId").asString())
                            for (condition in listOf(TimeInForce.GTC, TimeInForce.FOK)) {
                                val changed = orderBody("buyer", "BUY", quantity = 3, timeInForce = condition)
                                val conflict = post(http, url, orderPath, changed)
                                assertEquals(409, conflict.statusCode(), conflict.body())
                                assertEquals("REQUEST_CONTENT_CONFLICT", json.readTree(conflict.body()).path("status").asString())
                            }
                            awaitOrderBook(http, url, through = 3, askQuantity = 2, askPrice = 110)
                            assertEquals(fill, readOrderFills(http, url, orderId).fills.single())
                            assertEquals(committedLedger, storedLedgerRows(harness))
                            val afterReplay = checkNotNull(harness.fundsSnapshot.get())
                            assertEquals(3L, afterReplay.financial.lastAdmissionSequence)
                            val results = checkNotNull(afterReplay.results)
                            assertEquals(3L, results.streams.single().resultThrough)
                            assertFalse(afterReplay.financial.liveOrders.any { it.reservation.orderId.value == orderId })
                        }
                    }
                } finally {
                    harness.settlementGate.paused.set(false)
                }
            }
        }
    }

    @Test
    fun `지정가 IOC 매도는 한 개 체결 뒤 코인 두 개를 반환한다`() {
        withTradingNodes(archiveQuery = true, takerFeeRate = FeeRate(10_000)) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    val (filledMaker, outsideMaker) =
                        prepareLimitOrderBook(
                            harness,
                            http,
                            url,
                            makerUser = "buyer",
                            makerSide = "BUY",
                            levels = listOf(100L to 1L, 90L to 2L),
                        )
                    val request = orderBody("seller", "SELL", quantity = 3, timeInForce = TimeInForce.IOC)
                    val response = post(http, url, "/markets/BTC-USDT/orders", request)
                    assertEquals(202, response.statusCode(), response.body())
                    val orderId = json.readTree(response.body()).path("orderId").asString()
                    awaitLimitIocOrder(http, url, orderId, "APPLIED")
                    awaitBalance(http, url, "BTC", sequence = 6, available = 2, reserved = 0, userId = "seller")
                    awaitBalance(http, url, "USDT", sequence = 6, available = 99, reserved = 0, userId = "seller")
                    awaitQuery(harness, http, url, outsideMaker, "RESTING", filled = 0, remaining = 2, cancelled = 0)
                    awaitOrderBook(http, url, through = 3, bidQuantity = 2, bidPrice = 90)
                    val fill = readOrderFills(http, url, orderId).fills.single()
                    assertEquals(HttpOrderFill(fill.tradeId, 100, 1, "TAKER", "COMPLETED", usdtFee(1)), fill)
                    assertEquals(fill.tradeId, readOrderFills(http, url, filledMaker).fills.single().tradeId)
                    assertPartialFillRelease(storedLedgerRows(harness), user = "seller", asset = "BTC", amount = 2)
                }
            }
        }
    }

    @Test
    fun `지정가 GTD 매수는 부분 체결 뒤 유휴 상태에서 만료되고 재기동 뒤 200을 한 번 반환한다`() {
        withTradingNodes(archiveQuery = true, sourceRestart = true) { harness ->
            HttpClient.newHttpClient().use { http ->
                val ordersPath = "/markets/BTC-USDT/orders"
                try {
                    val (orderId, request) =
                        archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                            val url = wasUrl(was)
                            prepareLimitOrderBook(harness, http, url, "seller", "SELL", listOf(100L to 1L))
                            val expiry = Instant.ofEpochMilli(System.currentTimeMillis() + 12_000)
                            val body = orderBody("buyer", "BUY", quantity = 3, timeInForce = TimeInForce.GTD, expiresAt = expiry)
                            val submit = post(http, url, ordersPath, body)
                            assertEquals(202, submit.statusCode(), submit.body())
                            val id = json.readTree(submit.body()).path("orderId").asString()
                            awaitQuery(harness, http, url, id, "PARTIALLY_FILLED", filled = 1, remaining = 2, cancelled = 0)
                            awaitBalance(http, url, "USDT", sequence = 5, available = 700, reserved = 200)
                            awaitOrderBook(http, url, through = 2, bidQuantity = 2)
                            harness.settlementGate.paused.set(true)
                            takeSnapshot(harness.fundsNode, harness.funds)
                            takeSnapshot(harness.matchingNode, harness.funds)
                            awaitExpiredGtd(http, url, id, "PENDING", filled = 1, cancelled = 2)
                            awaitOrderBook(http, url, through = 3)
                            awaitBalance(http, url, "USDT", sequence = 5, available = 700, reserved = 200)
                            id to body
                        }

                    harness.funds.close()
                    harness.fundsNode.close()
                    harness.matchingNode.close()
                    withRestartedTradingNodes(harness, expectedResultThrough = 2) {
                        archiveBalanceWas(harness, run = 1, orderBookEnabled = true).use { was ->
                            val url = wasUrl(was)
                            awaitExpiredGtd(http, url, orderId, "PENDING", filled = 1, cancelled = 2)
                            harness.settlementGate.paused.set(false)
                            awaitExpiredGtd(http, url, orderId, "APPLIED", filled = 1, cancelled = 2)
                            awaitBalance(http, url, "USDT", sequence = 6, available = 900, reserved = 0)
                            awaitBalance(http, url, "BTC", sequence = 6, available = 1, reserved = 0)
                            awaitOrderBook(http, url, through = 3)
                            val ledger = storedLedgerRows(harness)
                            assertPartialFillRelease(ledger, user = "buyer", asset = "USDT", amount = 200)
                            assertEquals(1, readOrderFills(http, url, orderId).fills.size)

                            val repeated = post(http, url, ordersPath, request)
                            assertEquals(202, repeated.statusCode(), repeated.body())
                            assertEquals(orderId, json.readTree(repeated.body()).path("orderId").asString())
                            val changed =
                                orderBody(
                                    "buyer",
                                    "BUY",
                                    quantity = 3,
                                    timeInForce = TimeInForce.GTD,
                                    expiresAt = Instant.ofEpochMilli(System.currentTimeMillis() + 50_000),
                                )
                            val conflict = post(http, url, ordersPath, changed)
                            assertEquals(409, conflict.statusCode(), conflict.body())
                            assertEquals(ledger, storedLedgerRows(harness))
                        }
                    }
                } finally {
                    harness.settlementGate.paused.set(false)
                }
            }
        }
    }

    @Test
    fun `지정가 GTD 매도는 무입력 만료 뒤 미체결 자산을 돌려주고 주문 목록에 마감을 표시한다`() {
        withTradingNodes(archiveQuery = true) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    prepareLimitOrderBook(harness, http, url, "buyer", "BUY", listOf(100L to 1L))
                    val expiry = Instant.ofEpochMilli(System.currentTimeMillis() + 6_000)
                    val body = orderBody("seller", "SELL", quantity = 3, timeInForce = TimeInForce.GTD, expiresAt = expiry)
                    val submit = post(http, url, "/markets/BTC-USDT/orders", body)
                    assertEquals(202, submit.statusCode(), submit.body())
                    val orderId = json.readTree(submit.body()).path("orderId").asString()
                    awaitOrderBook(http, url, through = 2, askQuantity = 2)
                    awaitExpiredGtd(http, url, orderId, "APPLIED", filled = 1, cancelled = 2)
                    awaitBalance(http, url, "BTC", sequence = 6, available = 2, reserved = 0, userId = "seller")
                    awaitBalance(http, url, "USDT", sequence = 6, available = 100, reserved = 0, userId = "seller")
                    awaitOrderBook(http, url, through = 3)
                    val listRequest =
                        HttpRequest
                            .newBuilder(URI.create("$url/api/trading/v3/orders?userId=seller"))
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build()
                    val list = http.send(listRequest, HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, list.statusCode(), list.body())
                    val order = json.readTree(list.body()).path("orders").first()
                    assertEquals(orderId, order.path("orderId").asString())
                    assertEquals("EXPIRED", order.path("state").asString())
                    assertEquals(expiry, Instant.parse(order.path("expiresAt").asString()))
                    assertPartialFillRelease(storedLedgerRows(harness), user = "seller", asset = "BTC", amount = 2)
                }
            }
        }
    }

    @Test
    fun `지정가 GTD는 매칭 리더가 바뀌어도 새 주문 없이 잔량을 만료한다`() {
        val basePort = testSettings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val fees = MakerTakerFeeRates(makerFeeRate = FeeRate.ZERO, takerFeeRate = FeeRate.ZERO)
        val manifest = directory.resolve("gtd-failover.bin")
        Files.write(manifest, BoundedTradingStateCodec().encodeManifest(testSettings.manifest(fees, 8)))
        val funds = settings(manifest, TradingServiceRole.FUNDS, basePort, archiveQuery = true)
        val matching = settings(manifest, TradingServiceRole.MATCHING, basePort, archiveQuery = true)
        val (fundsCluster, matchingCluster) = ArchiveReplayCluster.startBoth(funds, matching)
        fundsCluster.use {
            matchingCluster.use {
                MediaDriver
                    .launch(
                        MediaDriver
                            .Context()
                            .aeronDirectoryName(directory.resolve("gtd-failover-client").toString())
                            .dirDeleteOnShutdown(true)
                            .threadingMode(ThreadingMode.SHARED),
                    ).use { driver ->
                        val endpoint = prepareArchiveTrading(driver, fundsCluster, matchingCluster, tradeCount = 5)
                        val expiry = System.currentTimeMillis() + 12_000
                        val (buy, first) =
                            SplitOrderDeliveryClient(endpoint, 10_000).use { client ->
                                for (user in listOf("buyer", "seller")) {
                                    val rotate = BoundedTradingCommand.Rotate(UserId(user), 0, 0)
                                    assertEquals("ISSUED", client.request(SplitOrderDeliveryCommand.Control(rotate)).code)
                                }
                                val market = MarketId("BTC-USDT")
                                val buyIntent =
                                    OrderIntent(
                                        market,
                                        1,
                                        Side.BUY,
                                        OrderType.LIMIT,
                                        TimeInForce.GTD,
                                        Price(100),
                                        Quantity(3),
                                        expiresAtEpochMillis = expiry,
                                    )
                                val sellIntent =
                                    OrderIntent(
                                        market,
                                        1,
                                        Side.SELL,
                                        OrderType.LIMIT,
                                        TimeInForce.GTC,
                                        Price(100),
                                        Quantity(1),
                                    )
                                val buy = BoundedTradingCommand.Admit(RequestToken(UserId("buyer"), 0, 1, 1), buyIntent)
                                val sell = BoundedTradingCommand.Admit(RequestToken(UserId("seller"), 0, 1, 1), sellIntent)
                                val first = client.request(SplitOrderDeliveryCommand.Control(buy))
                                assertEquals("ACCEPTED", first.code)
                                assertEquals("ACCEPTED", client.request(SplitOrderDeliveryCommand.Control(sell)).code)
                                buy to first
                            }
                        awaitArchiveSettlement(endpoint, 2)
                        val oldLeader = matchingCluster.awaitLeader()
                        matchingCluster.stopLeader(oldLeader)
                        matchingCluster.awaitLeader(after = oldLeader)
                        assertTrue(System.currentTimeMillis() < expiry, "새 리더가 만료 전에 선출되어야 한다")
                        SplitOrderDeliveryClient(endpoint, 10_000).use { client ->
                            val progress = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)
                            await("새 리더가 유휴 GTD를 만료하고 자금이 결과 3까지 처리") {
                                val marketProgress =
                                    client
                                        .request(progress)
                                        .control
                                        ?.markets
                                        ?.singleOrNull()
                                marketProgress?.dispatchIssued == 2L && marketProgress.settledDispatchThrough == 2L &&
                                    marketProgress.settledResultThrough == 3L
                            }
                            val repeated = client.request(SplitOrderDeliveryCommand.Control(buy))
                            assertEquals(first.control?.admission, repeated.control?.admission)
                            matchingCluster.assertHealthy()
                            fundsCluster.assertHealthy()
                        }
                    }
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false, false, 0, 200", "true, false, 0, 200", "true, false, 10000, 202", "false, true, 10000, 202")
    fun `funds2 follower ledger bytes match elected funds Archive through partial fill and cancel`(
        deferred: Boolean,
        reuseSettlementPostings: Boolean,
        feePpm: Long,
        expectedRefund: Long,
    ) {
        val basePort = testSettings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val fees = MakerTakerFeeRates(makerFeeRate = FeeRate(feePpm), takerFeeRate = FeeRate(feePpm))
        val manifest = directory.resolve("follower-ledger-parity.bin")
        Files.write(manifest, BoundedTradingStateCodec().encodeManifest(testSettings.manifest(fees, 8)))
        val fundsSettings = settings(manifest, TradingServiceRole.FUNDS, basePort, archiveQuery = true)
        val matchingSettings = settings(manifest, TradingServiceRole.MATCHING, basePort, archiveQuery = true)
        val capture = FollowerFundsLedgerCapture(deferSingleFill = deferred, reuseSettlementPostings = reuseSettlementPostings)
        val (funds, matching) =
            ArchiveReplayCluster.startBoth(fundsSettings, matchingSettings, fundsFollowerLedgerCapture = capture)
        funds.use {
            matching.use {
                val leader = funds.awaitLeader()
                assertTrue(leader.memberId in 0..1)
                MediaDriver
                    .launch(
                        MediaDriver
                            .Context()
                            .aeronDirectoryName(directory.resolve("follower-ledger-client").toString())
                            .dirDeleteOnShutdown(true)
                            .threadingMode(ThreadingMode.SHARED),
                    ).use { driver ->
                        val endpoint = prepareArchiveTrading(driver, funds, matching, tradeCount = 5)
                        val market = MarketId("BTC-USDT")
                        val buyer = UserId("buyer")
                        val seller = UserId("seller")
                        val progress = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)
                        val cut =
                            SplitOrderDeliveryClient(endpoint, 10_000).use { client ->
                                for (user in listOf(buyer, seller)) {
                                    val rotate = BoundedTradingCommand.Rotate(user, 0, 0)
                                    assertEquals("ISSUED", client.request(SplitOrderDeliveryCommand.Control(rotate)).code)
                                }
                                val bid = OrderIntent(market, 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(3))
                                val ask = OrderIntent(market, 1, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(1))
                                val buy =
                                    SplitOrderDeliveryCommand.Control(
                                        BoundedTradingCommand.Admit(RequestToken(buyer, 0, 1, 1), bid),
                                    )
                                val sell =
                                    SplitOrderDeliveryCommand.Control(
                                        BoundedTradingCommand.Admit(RequestToken(seller, 0, 1, 1), ask),
                                    )
                                val accepted = client.request(buy)
                                assertEquals("ACCEPTED", accepted.code)
                                awaitArchiveSettlement(endpoint, 1)
                                assertEquals("ACCEPTED", client.request(sell).code)
                                awaitArchiveSettlement(endpoint, 2)
                                val orderId = checkNotNull(accepted.control?.admission?.orderId)
                                val cancel =
                                    SplitOrderDeliveryCommand.Cancel(
                                        RequestToken(buyer, 0, 1, 2),
                                        CancelIntent(market, orderId, 1),
                                    )
                                val cancelled = client.request(cancel)
                                assertEquals("ACCEPTED", cancelled.code)
                                await("cancel settles through result 3") {
                                    client
                                        .request(progress)
                                        .control
                                        ?.markets
                                        ?.single()
                                        ?.settledResultThrough == 3L
                                }
                                assertEquals("ACCEPTED", client.request(cancel).code)
                                checkNotNull(client.request(progress).control).appliedLogPosition
                            }
                        await("funds2 applied parity cut", { capture.invalidated ?: "captured through ${capture.through}" }) {
                            capture.invalidated != null || capture.through >= cut
                        }
                        assertNull(capture.invalidated)
                        assertEquals(if (deferred) 1L else 0L, capture.deferredSingleFills)
                        val members =
                            funds.memberSettings.map {
                                SplitArchiveMember(it.transport.memberId, it.transport.driverDirectory, it.transport.clusterDirectory)
                            }
                        val configuration = funds.settings.configuration
                        AeronSplitArchiveSource(members, funds.settings.clusterId, configuration.resultTopologySha256).use { source ->
                            val transactions = capture.verifyThrough(source, configuration, cut, leader.term)
                            assertEquals(
                                listOf(
                                    LedgerTransactionType.OPENING,
                                    LedgerTransactionType.OPENING,
                                    LedgerTransactionType.RESERVE,
                                    LedgerTransactionType.RESERVE,
                                    LedgerTransactionType.SETTLEMENT,
                                    LedgerTransactionType.RELEASE,
                                ),
                                transactions.map { it.transactionType },
                            )
                            val buyerCredit =
                                transactions.last().postings.single {
                                    it.accountId == "USER:buyer:USDT:AVAILABLE" && it.side == LedgerPostingSide.CREDIT
                                }
                            assertEquals(expectedRefund, buyerCredit.amount.value)
                            val chargedFees =
                                transactions
                                    .single { it.transactionType == LedgerTransactionType.SETTLEMENT }
                                    .postings
                                    .filter { it.accountId == "SYSTEM:USDT:FEE_REVENUE" }
                                    .sumOf { it.amount.value }
                            assertEquals(2 * 100 * feePpm / FeeRate.DENOMINATOR, chargedFees)
                        }
                        funds.stopLeader(leader)
                        funds.awaitLeader(after = leader)
                        SplitOrderDeliveryClient(endpoint, 10_000).use { client ->
                            assertEquals("PROGRESS", client.request(progress).code)
                        }
                        await("old fixture capture invalidates on election") { capture.invalidated != null }
                        AeronSplitArchiveSource(members, funds.settings.clusterId, configuration.resultTopologySha256).use { source ->
                            assertFailsWith<IllegalStateException> {
                                capture.verifyThrough(source, configuration, cut, leader.term)
                            }
                        }
                        funds.assertHealthy()
                        matching.assertHealthy()
                    }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `one bounded Archive replay follows a growing cut and renews after leader replacement`(reuseRecordingLog: Boolean) {
        val basePort = testSettings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val fees = MakerTakerFeeRates(makerFeeRate = FeeRate.ZERO, takerFeeRate = FeeRate.ZERO)
        val manifest = directory.resolve("archive-follow-replay.bin")
        Files.write(manifest, BoundedTradingStateCodec().encodeManifest(testSettings.manifest(fees, 8)))
        val fundsSettings = settings(manifest, TradingServiceRole.FUNDS, basePort, archiveQuery = true)
        val matchingSettings = settings(manifest, TradingServiceRole.MATCHING, basePort, archiveQuery = true)
        val (funds, matching) = ArchiveReplayCluster.startBoth(fundsSettings, matchingSettings, replicateMatching = false)

        funds.use {
            matching.use {
                MediaDriver
                    .launch(
                        MediaDriver
                            .Context()
                            .aeronDirectoryName(directory.resolve("archive-follow-replay-client").toString())
                            .dirDeleteOnShutdown(true)
                            .threadingMode(ThreadingMode.SHARED),
                    ).use { driver ->
                        val endpoint = prepareArchiveTrading(driver, funds, matching, tradeCount = 5)
                        val configuration = funds.settings.configuration
                        val members =
                            funds.memberSettings.map {
                                SplitArchiveMember(it.transport.memberId, it.transport.driverDirectory, it.transport.clusterDirectory)
                            }
                        val clusterId = funds.settings.clusterId
                        val metrics = ArchiveReplayReuseMetrics(reuseRecordingLog)
                        val followingMembers =
                            if (reuseRecordingLog) {
                                members.map { member ->
                                    val mirror = Files.createDirectory(directory.resolve("archive-follow-recording-${member.memberId}"))
                                    member.copy(clusterDirectory = mirror)
                                }
                            } else {
                                members
                            }

                        fun refreshFollowingRecordingLog(memberId: Int) {
                            val fileName = RecordingLog.RECORDING_LOG_FILE_NAME
                            val source = members.single { it.memberId == memberId }.clusterDirectory.resolve(fileName)
                            val mirror = followingMembers.single { it.memberId == memberId }.clusterDirectory
                            val replacement = Files.copy(source, mirror.resolve("replacement.log"))
                            Files.move(replacement, mirror.resolve(fileName), REPLACE_EXISTING)
                        }

                        fun openSource(reuse: ArchiveReplayReuseMetrics? = null) =
                            AeronSplitArchiveSource(
                                if (reuse == null) members else followingMembers,
                                clusterId,
                                configuration.resultTopologySha256,
                                replayReuse = reuse,
                            )

                        fun preparedPosition(user: String): Long =
                            SplitOrderDeliveryClient(endpoint, 10_000).use { client ->
                                val opening = OpeningBalance(user, UserId(user), AssetId("USDT"), Amount(100))
                                val payload = DevelopmentBalanceCommandPayload(opening, user, Instant.EPOCH)
                                val reply = client.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload)))
                                assertEquals("PREPARED", reply.code)
                                reply.appliedLogPosition
                            }

                        fun confirmRecorded(position: Long) {
                            openSource().use { proof ->
                                await("lookahead source reached $position") { proof.readThrough(0, position) {}.position == position }
                            }
                        }

                        openSource(metrics).use { following ->
                            openSource().use { finite ->
                                val followedProjection =
                                    SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureOrderQueryFacts = false)
                                val finiteProjection =
                                    SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureOrderQueryFacts = false)

                                fun comparePage(
                                    from: Long,
                                    to: Long,
                                    term: Long,
                                ): List<FundsLedgerBatch> {
                                    val current = funds.awaitLeader()
                                    assertEquals(term, current.term)
                                    assertTrue(current.committed >= to && current.applied >= to)

                                    val actual = ArrayList<RecordedApplicationFrame>()
                                    val expected = ArrayList<RecordedApplicationFrame>()
                                    val followedRead =
                                        if (reuseRecordingLog) {
                                            following.readThroughWithLookahead(from, to) { actual.add(it) }
                                        } else {
                                            following.readThrough(from, to) { actual.add(it) }
                                        }
                                    val finiteRead = finite.readThrough(from, to) { expected.add(it) }
                                    for (read in listOf(followedRead, finiteRead)) {
                                        assertEquals(to, read.position)
                                        assertEquals(term, read.leadershipTermId)
                                        assertTrue(read.caughtUp && read.livePosition >= to)
                                    }
                                    assertEquals(to, actual.last().position)
                                    assertEquals(term, actual.last().leadershipTermId)
                                    assertEquals(expected.size, actual.size)
                                    for ((stockFrame, followedFrame) in expected.zip(actual)) {
                                        assertEquals(stockFrame.position, followedFrame.position)
                                        assertEquals(stockFrame.leadershipTermId, followedFrame.leadershipTermId)
                                        assertEquals(stockFrame.clusterSessionId, followedFrame.clusterSessionId)
                                        assertEquals(stockFrame.timestamp, followedFrame.timestamp)
                                        assertContentEquals(stockFrame.bytes, followedFrame.bytes)
                                    }
                                    val expectedBatches = expected.flatMap(finiteProjection::applyLedger)
                                    val actualBatches = actual.flatMap(followedProjection::applyLedger)
                                    assertEquals(expectedBatches.size, actualBatches.size)
                                    for ((stockBatch, followedBatch) in expectedBatches.zip(actualBatches)) {
                                        assertContentEquals(
                                            FundsLedgerBatchCodec.encode(stockBatch),
                                            FundsLedgerBatchCodec.encode(followedBatch),
                                        )
                                    }
                                    return actualBatches
                                }

                                val leader = funds.awaitLeader()
                                if (reuseRecordingLog) refreshFollowingRecordingLog(leader.memberId)
                                val first = preparedPosition("archive-follow-first")
                                val bufferedSecond =
                                    if (reuseRecordingLog) {
                                        preparedPosition("archive-follow-second").also(::confirmRecorded)
                                    } else {
                                        null
                                    }
                                assertEquals(listOf(1L, 2L, 3L), comparePage(0, first, leader.term).map { it.sequence })
                                assertEquals(if (reuseRecordingLog) 1L else 0L, metrics.lookaheadOfferedPages.sum())
                                assertEquals(1L, metrics.replayStarts.sum())
                                assertEquals(0L, metrics.reusedPages.sum())

                                val idle =
                                    if (reuseRecordingLog) {
                                        following.readThroughWithLookahead(
                                            first,
                                            first,
                                        ) { error("idle replay emitted an application frame") }
                                    } else {
                                        following.readThrough(first, first) { error("idle replay emitted an application frame") }
                                    }
                                assertEquals(first, idle.position)
                                assertTrue(idle.caughtUp)
                                assertEquals(1L, metrics.replayStarts.sum())
                                assertEquals(0L, metrics.reusedPages.sum())

                                val second = bufferedSecond ?: preparedPosition("archive-follow-second")
                                assertTrue(first < second && second < TradingAeronRuntime.TERM_LENGTH_BYTES)
                                val beforeReplacement =
                                    LedgerPublicationPosition(second, comparePage(first, second, leader.term).single().sequence)
                                assertEquals(4L, beforeReplacement.ledgerSequence)
                                assertEquals(1L, metrics.replayStarts.sum())
                                assertEquals(1L, metrics.reusedPages.sum())
                                assertEquals(0L, metrics.boundaryReopens.sum())
                                assertEquals(if (reuseRecordingLog) 1L else 0L, metrics.recordingLogHandleReusedPages.sum())
                                if (bufferedSecond != null) {
                                    assertTrue(metrics.previouslyOfferedBytesConsumed.sum() >= second - first)
                                    val cutInsideFrame = second - FrameDescriptor.FRAME_ALIGNMENT
                                    assertTrue(cutInsideFrame > first)
                                    openSource(ArchiveReplayReuseMetrics()).use { partial ->
                                        assertEquals(first, partial.readThroughWithLookahead(0, first) {}.position)
                                        val leaked = ArrayList<RecordedApplicationFrame>()
                                        val read =
                                            runCatching { partial.readThroughWithLookahead(first, cutInsideFrame) { leaked.add(it) } }
                                        assertTrue(leaked.isEmpty(), "incomplete cut emitted a frame: $leaked")
                                        read.getOrNull()?.let { assertTrue(it.position in first..cutInsideFrame) }
                                    }
                                }

                                val saved =
                                    if (reuseRecordingLog) {
                                        refreshFollowingRecordingLog(leader.memberId)
                                        val afterReplacement = preparedPosition("archive-follow-replaced-recording-log")
                                        // Leave a complete old-term frame inside the accepted raw window before electing another leader.
                                        preparedPosition("archive-follow-buffered-before-election").also(::confirmRecorded)
                                        val batch = comparePage(second, afterReplacement, leader.term).single()
                                        assertEquals(5L, batch.sequence)
                                        assertEquals(1L, metrics.recordingLogOverlapChecks.sum())
                                        assertEquals(2L, metrics.replayStarts.sum())
                                        LedgerPublicationPosition(afterReplacement, batch.sequence)
                                    } else {
                                        beforeReplacement
                                    }

                                val oldLeader = funds.awaitLeader()
                                funds.stopLeader(oldLeader)
                                val successor = funds.awaitLeader(after = oldLeader)
                                if (reuseRecordingLog) refreshFollowingRecordingLog(successor.memberId)
                                val third = preparedPosition("archive-follow-third")
                                val afterRollover = comparePage(saved.logPosition, third, successor.term)
                                val expectedSequences =
                                    if (reuseRecordingLog) {
                                        listOf(saved.ledgerSequence + 1, saved.ledgerSequence + 2)
                                    } else {
                                        listOf(saved.ledgerSequence + 1)
                                    }
                                assertEquals(expectedSequences, afterRollover.map { it.sequence })
                                assertEquals(if (reuseRecordingLog) 3L else 2L, metrics.replayStarts.sum())
                                assertEquals(if (reuseRecordingLog) 4L else 3L, metrics.verifiedPages.sum())
                                assertEquals(0L, metrics.recordingLogFreshFallbacks.sum())
                                assertEquals(if (reuseRecordingLog) 1L else 0L, metrics.recordingLogHandleReusedPages.sum())
                                assertNull(metrics.fallbackReason)

                                val sent = ArrayList<LedgerPublicationFrame>()
                                val checkpoint =
                                    object : FundsLedgerPublisher {
                                        override fun resumePosition(): LedgerPublicationPosition = saved

                                        override fun publish(frames: List<LedgerPublicationFrame>) {
                                            sent.addAll(frames)
                                        }

                                        override fun close() = Unit
                                    }
                                ArchiveFundsLedgerPublication(
                                    openSource(),
                                    configuration,
                                    checkpoint,
                                    ledgerOnlyReplay = true,
                                ).use { publication ->
                                    assertEquals(saved, publication.start())
                                    assertTrue(sent.isEmpty())
                                    assertEquals(
                                        LedgerPublicationPosition(third, afterRollover.last().sequence),
                                        publication.publishThrough(third),
                                    )
                                }
                                val restartedBatches = sent.flatMap { it.batches }
                                assertEquals(afterRollover.size, restartedBatches.size)
                                for ((expected, actual) in afterRollover.zip(restartedBatches)) {
                                    assertContentEquals(FundsLedgerBatchCodec.encode(expected), FundsLedgerBatchCodec.encode(actual))
                                }
                            }
                        }
                        funds.assertHealthy()
                        matching.assertHealthy()
                    }
            }
        }
    }

    private fun awaitExpiredGtd(
        http: HttpClient,
        url: String,
        orderId: String,
        financialStatus: String,
        filled: Long,
        cancelled: Long,
    ) {
        var last: HttpResponse<String>? = null
        await("GTD $orderId 만료 $cancelled·반환 $financialStatus", { "HTTP ${last?.statusCode()} ${last?.body()}" }) {
            val response = getQuery(http, url, orderId)
            last = response
            val order = response.orderIfReady(orderId) ?: return@await false
            order.path("timeInForce").asString() == "GTD" &&
                order.path("state").asString() == "EXPIRED" && order.path("financialStatus").asString() == financialStatus &&
                order.path("filledQuantity").longValue(-1) == filled && order.path("remainingQuantity").longValue(-1) == 0L &&
                order.path("cancelledQuantity").longValue(-1) == cancelled
        }
    }

    @Test
    fun `지정가 FOK 매수는 두 개의 호가를 그대로 두고 재기동 뒤 예약을 한 번만 반환한다`() {
        withTradingNodes(
            archiveQuery = true,
            sourceRestart = true,
            takerFeeRate = FeeRate(10_000),
            buyerOpeningAmount = 10_000,
            sellerOpeningAmount = 10,
        ) { harness ->
            HttpClient.newHttpClient().use { http ->
                val orderPath = "/markets/BTC-USDT/orders"
                val request = orderBody("buyer", "BUY", quantity = 3, price = 1_000, timeInForce = TimeInForce.FOK)
                try {
                    val (orderId, makers) =
                        archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                            val url = wasUrl(was)
                            val makers =
                                prepareLimitOrderBook(
                                    harness,
                                    http,
                                    url,
                                    makerUser = "seller",
                                    makerSide = "SELL",
                                    levels = listOf(900L to 1L, 900L to 1L),
                                    buyerOpeningAmount = 10_000,
                                )
                            harness.settlementGate.paused.set(true)
                            val accepted = post(http, url, orderPath, request)
                            assertEquals(202, accepted.statusCode(), accepted.body())
                            val id = json.readTree(accepted.body()).path("orderId").asString()
                            awaitLimitFokOrder(http, url, id, "TERMINATED", "PENDING", filled = 0, cancelled = 3)
                            awaitBalance(http, url, "USDT", sequence = 5, available = 6_970, reserved = 3_030)
                            awaitOrderBook(http, url, through = 3, askQuantity = 2, askPrice = 900)
                            assertTrue(readOrderFills(http, url, id).fills.isEmpty())
                            for (maker in makers) {
                                awaitQuery(harness, http, url, maker, "RESTING", filled = 0, remaining = 1, cancelled = 0)
                            }

                            takeSnapshot(harness.fundsNode, harness.funds)
                            takeSnapshot(harness.matchingNode, harness.funds)
                            id to makers
                        }

                    harness.funds.close()
                    harness.fundsNode.close()
                    harness.matchingNode.close()
                    withRestartedTradingNodes(harness, expectedResultThrough = 2) {
                        archiveBalanceWas(harness, run = 1, orderBookEnabled = true).use { was ->
                            val url = wasUrl(was)
                            awaitLimitFokOrder(http, url, orderId, "TERMINATED", "PENDING", filled = 0, cancelled = 3)
                            awaitBalance(http, url, "USDT", sequence = 5, available = 6_970, reserved = 3_030)
                            val beforeRelease = storedLedgerRows(harness)
                            val repeatedPending = post(http, url, orderPath, request)
                            assertEquals(202, repeatedPending.statusCode(), repeatedPending.body())
                            assertEquals(orderId, json.readTree(repeatedPending.body()).path("orderId").asString())
                            assertEquals(beforeRelease, storedLedgerRows(harness))

                            harness.settlementGate.paused.set(false)
                            awaitLimitFokOrder(http, url, orderId, "TERMINATED", "APPLIED", filled = 0, cancelled = 3)
                            awaitBalance(http, url, "USDT", sequence = 6, available = 10_000, reserved = 0)
                            awaitBalance(http, url, "BTC", sequence = 6, available = 8, reserved = 2, userId = "seller")
                            awaitOrderBook(http, url, through = 3, askQuantity = 2, askPrice = 900)

                            val ledger = storedLedgerRows(harness)
                            assertEquals((1L..6L).toList(), ledger.map { it.getValue("sequence") })
                            val transactions = ledger.flatMap { readRecoveryTransactions(it.getValue("transactions") as String) }
                            assertEquals(3, transactions.count { it.transactionType == LedgerTransactionType.RESERVE })
                            val buyerReserve =
                                transactions.single {
                                    it.transactionType == LedgerTransactionType.RESERVE &&
                                        it.postings.any { posting -> posting.accountId == "USER:buyer:USDT:HOLD" }
                                }
                            assertEquals(listOf(Amount(3_030), Amount(3_030)), buyerReserve.postings.map { it.amount })
                            assertFalse(transactions.any { it.transactionType == LedgerTransactionType.SETTLEMENT })
                            val release = transactions.single { it.transactionType == LedgerTransactionType.RELEASE }
                            assertEquals(
                                listOf(
                                    LedgerPosting("USER:buyer:USDT:HOLD", AssetId("USDT"), LedgerPostingSide.DEBIT, Amount(3_030)),
                                    LedgerPosting("USER:buyer:USDT:AVAILABLE", AssetId("USDT"), LedgerPostingSide.CREDIT, Amount(3_030)),
                                ),
                                release.postings,
                            )

                            val newAsk = orderBody("seller", "SELL", quantity = 1, price = 900, sequence = 3)
                            val accepted = post(http, url, orderPath, newAsk)
                            assertEquals(202, accepted.statusCode(), accepted.body())
                            awaitOrderBook(http, url, through = 4, askQuantity = 3, askPrice = 900)
                            awaitBalance(http, url, "BTC", sequence = 7, available = 7, reserved = 3, userId = "seller")
                            val ledgerWithNewAsk = storedLedgerRows(harness)
                            val repeated = post(http, url, orderPath, request)
                            assertEquals(202, repeated.statusCode(), repeated.body())
                            assertEquals(orderId, json.readTree(repeated.body()).path("orderId").asString())
                            awaitLimitFokOrder(http, url, orderId, "TERMINATED", "APPLIED", filled = 0, cancelled = 3)
                            awaitBalance(http, url, "USDT", sequence = 7, available = 10_000, reserved = 0)
                            awaitOrderBook(http, url, through = 4, askQuantity = 3, askPrice = 900)
                            val fills = readOrderFills(http, url, orderId)
                            assertTrue(fills.fills.isEmpty())
                            assertNull(fills.settledFeeTotal)
                            for (maker in makers) assertTrue(readOrderFills(http, url, maker).fills.isEmpty())
                            assertEquals(ledgerWithNewAsk, storedLedgerRows(harness))
                        }
                    }
                } finally {
                    harness.settlementGate.paused.set(false)
                }
            }
        }
    }

    @Test
    fun `지정가 FOK 매도는 여러 상대 호가에 전량 체결하고 실제 수수료를 반영한다`() {
        withTradingNodes(
            archiveQuery = true,
            takerFeeRate = FeeRate(10_000),
            buyerOpeningAmount = 10_000,
            sellerOpeningAmount = 10,
        ) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    val makers =
                        prepareLimitOrderBook(
                            harness,
                            http,
                            url,
                            makerUser = "buyer",
                            makerSide = "BUY",
                            levels = listOf(1_100L to 1L, 1_000L to 2L),
                            buyerOpeningAmount = 10_000,
                        )
                    val orderPath = "/markets/BTC-USDT/orders"
                    val changedCondition = orderBody("buyer", "BUY", quantity = 1, price = 1_100, timeInForce = TimeInForce.FOK)
                    val conflict = post(http, url, orderPath, changedCondition)
                    assertEquals(409, conflict.statusCode(), conflict.body())
                    assertEquals("REQUEST_CONTENT_CONFLICT", json.readTree(conflict.body()).path("status").asString())

                    val request = orderBody("seller", "SELL", quantity = 3, price = 1_000, timeInForce = TimeInForce.FOK)
                    val accepted = post(http, url, orderPath, request)
                    assertEquals(202, accepted.statusCode(), accepted.body())
                    val orderId = json.readTree(accepted.body()).path("orderId").asString()
                    awaitLimitFokOrder(http, url, orderId, "FILLED", "APPLIED", filled = 3, cancelled = 0)
                    awaitBalance(http, url, "BTC", sequence = 6, available = 7, reserved = 0, userId = "seller")
                    awaitBalance(http, url, "USDT", sequence = 6, available = 3_069, reserved = 0, userId = "seller")
                    awaitOrderBook(http, url, through = 3)

                    val fills = readOrderFills(http, url, orderId)
                    val makerTrades = makers.map { readOrderFills(http, url, it).fills.single().tradeId }
                    assertEquals(
                        listOf(
                            HttpOrderFill(makerTrades[0], 1_100, 1, "TAKER", "COMPLETED", usdtFee(11)),
                            HttpOrderFill(makerTrades[1], 1_000, 2, "TAKER", "COMPLETED", usdtFee(20)),
                        ),
                        fills.fills,
                    )
                    assertEquals(usdtFee(31), fills.settledFeeTotal)
                    val ledger = storedLedgerRows(harness)
                    val transactions = ledger.flatMap { readRecoveryTransactions(it.getValue("transactions") as String) }
                    assertEquals(2, transactions.count { it.transactionType == LedgerTransactionType.SETTLEMENT })
                    assertFalse(transactions.any { it.transactionType == LedgerTransactionType.RELEASE })
                }
            }
        }
    }

    private fun awaitLimitFokOrder(
        http: HttpClient,
        url: String,
        orderId: String,
        state: String,
        financialStatus: String,
        filled: Long,
        cancelled: Long,
    ) {
        var last: HttpResponse<String>? = null
        await("지정가 FOK $orderId $state 체결 $filled·자동 취소 $cancelled·정산 $financialStatus", { "HTTP ${last?.statusCode()} ${last?.body()}" }) {
            val response = getQuery(http, url, orderId)
            last = response
            val order = response.orderIfReady(orderId) ?: return@await false
            order.path("orderType").asString() == "LIMIT" &&
                order.path("timeInForce").asString() == "FOK" &&
                order.path("state").asString() == state && order.path("financialStatus").asString() == financialStatus &&
                order.path("initialQuantity").longValue(-1) == 3L && order.path("filledQuantity").longValue(-1) == filled &&
                order.path("remainingQuantity").longValue(-1) == 0L && order.path("cancelledQuantity").longValue(-1) == cancelled
        }
    }

    private fun prepareLimitOrderBook(
        harness: TradingHarness,
        http: HttpClient,
        url: String,
        makerUser: String,
        makerSide: String,
        levels: List<Pair<Long, Long>>,
        buyerOpeningAmount: Long = 1_000,
    ): List<String> {
        awaitBalance(http, url, "USDT", sequence = 2, available = buyerOpeningAmount, reserved = 0) {
            projectionDiagnostics(harness)
        }
        for (user in listOf("buyer", "seller")) {
            val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
            assertEquals(200, epoch.statusCode(), epoch.body())
        }
        return levels.mapIndexed { index, (price, quantity) ->
            val request = orderBody(makerUser, makerSide, quantity, price = price, sequence = index + 1L)
            val response = post(http, url, "/markets/BTC-USDT/orders", request)
            assertEquals(202, response.statusCode(), response.body())
            val makerOrderId = json.readTree(response.body()).path("orderId").asString()
            awaitQuery(harness, http, url, makerOrderId, "RESTING", filled = 0, remaining = quantity, cancelled = 0)
            makerOrderId
        }
    }

    private fun awaitLimitIocOrder(
        http: HttpClient,
        url: String,
        orderId: String,
        financialStatus: String,
    ) {
        var last: HttpResponse<String>? = null
        await("지정가 IOC $orderId 체결 1·자동 취소 2·정산 $financialStatus", { "HTTP ${last?.statusCode()} ${last?.body()}" }) {
            val response = getQuery(http, url, orderId)
            last = response
            val order = response.orderIfReady(orderId) ?: return@await false
            order.path("orderType").asString() == "LIMIT" &&
                order.path("timeInForce").asString() == "IOC" &&
                order.path("state").asString() == "TERMINATED" && order.path("financialStatus").asString() == financialStatus &&
                order.path("initialQuantity").longValue(-1) == 3L && order.path("filledQuantity").longValue(-1) == 1L &&
                order.path("remainingQuantity").longValue(-1) == 0L && order.path("cancelledQuantity").longValue(-1) == 2L
        }
    }

    private fun assertPartialFillRelease(
        ledger: List<Map<String, Any?>>,
        user: String,
        asset: String,
        amount: Long,
    ) {
        assertEquals((1L..6L).toList(), ledger.map { it.getValue("sequence") })
        val transactions = ledger.flatMap { readRecoveryTransactions(it.getValue("transactions") as String) }
        assertEquals(1, transactions.count { it.transactionType == LedgerTransactionType.SETTLEMENT })
        val release = transactions.single { it.transactionType == LedgerTransactionType.RELEASE }
        assertEquals(
            listOf(
                LedgerPosting("USER:$user:$asset:HOLD", AssetId(asset), LedgerPostingSide.DEBIT, Amount(amount)),
                LedgerPosting("USER:$user:$asset:AVAILABLE", AssetId(asset), LedgerPostingSide.CREDIT, Amount(amount)),
            ),
            release.postings,
        )
    }

    private fun marketOrderBody(
        user: String,
        side: String,
        quantity: Long? = null,
        quoteBudget: Long? = null,
        sequence: Long = 1,
    ): String {
        val amount = if (side == "BUY") "\"quoteBudget\":${requireNotNull(quoteBudget)}" else "\"quantity\":${requireNotNull(quantity)}"
        return """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":1,""" +
            """"side":"$side","orderType":"MARKET","timeInForce":"IOC",$amount}"""
    }

    private fun awaitMarketOrder(
        http: HttpClient,
        url: String,
        orderId: String,
        financialStatus: String,
        filled: Long,
        marketId: String = "BTC-USDT",
    ): JsonNode {
        var last: HttpResponse<String>? = null
        await("시장가 $orderId 체결 $filled·정산 $financialStatus", { "마지막 응답 ${last?.statusCode()}: ${last?.body()}" }) {
            val response = getQuery(http, url, orderId, marketId = marketId)
            last = response
            val body = response.orderIfReady(orderId, marketId) ?: return@await false
            body.path("orderType").asString() == "MARKET" &&
                body.path("state").asString() == "TERMINATED" && body.path("filledQuantity").longValue() == filled &&
                body.path("financialStatus").asString() == financialStatus
        }
        return json.readTree(checkNotNull(last).body())
    }

    @Test
    fun `실제 HTTP 주문 거절은 자금과 주문장을 바꾸지 않고 다음 정상 주문을 받는다`() {
        withTradingNodes(archiveQuery = true) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    val orderPath = "/markets/BTC-USDT/orders"
                    val jdbc = harness.database.jdbc()

                    fun assertRefused(
                        body: String,
                        httpStatus: Int,
                        status: String,
                        reason: String,
                        path: String = orderPath,
                    ) {
                        val response = post(http, url, path, body)
                        assertEquals(httpStatus, response.statusCode(), response.body())
                        val refusal = json.readTree(response.body())
                        assertEquals(status, refusal.path("status").asString())
                        assertEquals(reason, refusal.path("reason").asString())
                        assertFalse(refusal.hasNonNull("orderId"))
                        assertFalse(refusal.hasNonNull("admissionSequence"))
                        assertFalse(refusal.hasNonNull("marketAdmissionSequence"))
                    }

                    awaitBalance(http, url, "USDT", sequence = 2, available = 1_000, reserved = 0)
                    awaitOrderBook(http, url, through = 0)
                    val openingLedger = storedLedgerRows(jdbc)
                    assertEquals(listOf(1L, 2L), openingLedger.map { it.getValue("sequence") })
                    val openingBalances = checkNotNull(harness.fundsSnapshot.get()).financial.balances
                    for (userId in listOf("buyer", "seller")) {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$userId","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                    }

                    val validBuy = orderBody("buyer", "BUY", quantity = 3)
                    val invalidInputs =
                        listOf(
                            validBuy.dropLast(1),
                            validBuy.replace("\"BUY\"", "\"UNKNOWN_SIDE\""),
                            validBuy.replace("\"buyer\"", "\"\""),
                            validBuy.replace("\"price\":100", "\"price\":0"),
                            orderBody("buyer", "BUY", quantity = 0),
                            orderBody("buyer", "BUY", quantity = 1, timeInForce = TimeInForce.IOC)
                                .dropLast(1) + ""","quoteBudget":300}""",
                            orderBody("buyer", "BUY", quantity = 1, timeInForce = TimeInForce.FOK)
                                .dropLast(1) + ""","quoteBudget":300}""",
                            marketOrderBody("buyer", "BUY", quoteBudget = 300).replace("\"IOC\"", "\"FOK\""),
                        )
                    for (request in invalidInputs) {
                        assertRefused(request, 400, "INVALID_INPUT", "INVALID_REQUEST")
                    }
                    assertRefused(
                        validBuy,
                        409,
                        "EXECUTION_CONTEXT_MISMATCH",
                        "EXECUTION_CONTEXT_MISMATCH",
                        path = "/markets/ETH-USDT/orders",
                    )

                    val unaffordableBuy = orderBody("buyer", "BUY", quantity = 11)
                    assertRefused(unaffordableBuy, 422, "REJECTED", "INSUFFICIENT_BALANCE")
                    assertRefused(unaffordableBuy, 422, "REJECTED", "INSUFFICIENT_BALANCE")
                    assertRefused(validBuy, 409, "REQUEST_CONTENT_CONFLICT", "REQUEST_CONTENT_CONFLICT")
                    assertRefused(orderBody("buyer", "SELL", 1, sequence = 2), 422, "REJECTED", "INSUFFICIENT_BALANCE")
                    assertRefused(orderBody("seller", "SELL", 4), 422, "REJECTED", "INSUFFICIENT_BALANCE")
                    val unaffordableIocSell = orderBody("seller", "SELL", 4, sequence = 2, timeInForce = TimeInForce.IOC)
                    val marketSell =
                        orderBody("seller", "SELL", 1, sequence = 3)
                            .replace("\"LIMIT\"", "\"MARKET\"")
                            .replace("\"price\":100,", "")
                    assertRefused(unaffordableIocSell, 422, "REJECTED", "INSUFFICIENT_BALANCE")
                    assertRefused(marketSell, 422, "REJECTED", "UNSUPPORTED_ORDER_CONDITION")

                    await("구매자와 판매자의 최초 거절이 자금 엔진에 기록됨") {
                        val state = harness.fundsSnapshot.get()?.financial
                        val channels = state?.inbox?.channels.orEmpty()
                        channels.any { it.userId.value == "buyer" && it.processedThrough == 2L } &&
                            channels.any { it.userId.value == "seller" && it.processedThrough == 3L }
                    }
                    val afterRejections = checkNotNull(harness.fundsSnapshot.get())
                    val financial = afterRejections.financial
                    val dispatch = afterRejections.dispatch.streams.single()
                    assertEquals(0L, financial.lastAdmissionSequence)
                    assertEquals(0L, dispatch.issued)
                    assertEquals(openingBalances, financial.balances)
                    assertTrue(financial.liveOrders.isEmpty())
                    assertTrue(financial.feeRevenueByAsset.isEmpty())
                    val rejectionReceipts = financial.inbox.channels.flatMap { channel -> channel.entries }
                    assertEquals(5, rejectionReceipts.size)
                    assertTrue(rejectionReceipts.all { it.receipt.code == AdmissionCode.REJECTED })
                    awaitBalance(http, url, "USDT", sequence = 2, available = 1_000, reserved = 0)
                    awaitBalance(http, url, "BTC", sequence = 2, available = 3, reserved = 0, userId = "seller")
                    val missingBitcoin = getBalance(http, url, "BTC")
                    assertEquals(404, missingBitcoin.statusCode(), missingBitcoin.body())
                    assertEquals(2L, json.readTree(missingBitcoin.body()).path("asOfLedgerSequence").longValue())
                    awaitOrderBook(http, url, through = 0)
                    assertEquals(openingLedger, storedLedgerRows(jdbc))

                    val first = post(http, url, orderPath, orderBody("buyer", "BUY", 3, sequence = 3))
                    assertEquals(202, first.statusCode(), first.body())
                    val firstReceipt = json.readTree(first.body())
                    assertEquals("ACCEPTED", firstReceipt.path("status").asString())
                    val firstOrderId = firstReceipt.path("orderId").asString()
                    assertTrue(firstOrderId.isNotBlank(), first.body())
                    assertEquals(1L, firstReceipt.path("admissionSequence").longValue())
                    assertEquals(1L, firstReceipt.path("marketAdmissionSequence").longValue())
                    awaitQuery(harness, http, url, firstOrderId, "RESTING", filled = 0, remaining = 3, cancelled = 0)
                    awaitOrderBook(http, url, through = 1, bidQuantity = 3)
                    awaitBalance(http, url, "USDT", sequence = 3, available = 700, reserved = 300)
                    awaitBalance(http, url, "BTC", sequence = 3, available = 0, reserved = 0)
                    val firstReserveLedger = storedLedgerRows(jdbc)
                    val firstReserveState = checkNotNull(harness.fundsSnapshot.get()).financial
                    val firstReservation = firstReserveState.liveOrders.single().reservation
                    assertEquals(Amount(300), firstReservation.remainingAmount)
                    assertEquals(Quantity(3), firstReservation.remainingQuantity)

                    assertRefused(orderBody("buyer", "SELL", 1, sequence = 4), 422, "REJECTED", "INSUFFICIENT_BALANCE")
                    await("0원 잔고의 거절이 자금 엔진에 기록됨") {
                        val state = harness.fundsSnapshot.get()?.financial
                        val channels = state?.inbox?.channels.orEmpty()
                        val channel = channels.find { it.userId.value == "buyer" }
                        val receipt = channel?.entries?.find { it.sequence == 4L }?.receipt
                        receipt?.code == AdmissionCode.REJECTED
                    }
                    val afterZeroBalanceRejection = checkNotNull(harness.fundsSnapshot.get())
                    val afterZeroBalance = afterZeroBalanceRejection.financial
                    val dispatchAfterZeroBalance = afterZeroBalanceRejection.dispatch.streams.single()
                    assertEquals(1L, afterZeroBalance.lastAdmissionSequence)
                    assertEquals(1L, dispatchAfterZeroBalance.issued)
                    assertEquals(firstReserveState.balances, afterZeroBalance.balances)
                    assertEquals(firstReservation, afterZeroBalance.liveOrders.single().reservation)
                    awaitQuery(harness, http, url, firstOrderId, "RESTING", filled = 0, remaining = 3, cancelled = 0)
                    awaitBalance(http, url, "USDT", sequence = 3, available = 700, reserved = 300)
                    awaitBalance(http, url, "BTC", sequence = 3, available = 0, reserved = 0)
                    awaitOrderBook(http, url, through = 1, bidQuantity = 3)
                    assertEquals(firstReserveLedger, storedLedgerRows(jdbc))

                    val second = post(http, url, orderPath, orderBody("buyer", "BUY", 1, sequence = 5))
                    assertEquals(202, second.statusCode(), second.body())
                    val secondReceipt = json.readTree(second.body())
                    assertEquals("ACCEPTED", secondReceipt.path("status").asString())
                    val secondOrderId = secondReceipt.path("orderId").asString()
                    assertTrue(secondOrderId.isNotBlank() && secondOrderId != firstOrderId, second.body())
                    assertEquals(2L, secondReceipt.path("admissionSequence").longValue())
                    assertEquals(2L, secondReceipt.path("marketAdmissionSequence").longValue())
                    awaitQuery(harness, http, url, secondOrderId, "RESTING", filled = 0, remaining = 1, cancelled = 0)
                    awaitOrderBook(http, url, through = 2, bidQuantity = 4)
                    awaitBalance(http, url, "USDT", sequence = 4, available = 600, reserved = 400)
                    await("자금 엔진이 두 미체결 주문의 매칭 결과를 모두 반영함") {
                        val results = harness.fundsSnapshot.get()?.results
                        val stream = results?.streams?.single()
                        stream?.resultThrough == 2L
                    }
                    val finalFunds = checkNotNull(harness.fundsSnapshot.get()).financial
                    val remainingByOrder =
                        finalFunds.liveOrders.associate { live ->
                            val reservation = live.reservation
                            reservation.orderId.value to reservation.remainingAmount
                        }
                    assertEquals(mapOf(firstOrderId to Amount(300), secondOrderId to Amount(100)), remainingByOrder)
                    assertTrue(finalFunds.feeRevenueByAsset.isEmpty())

                    val rows = archiveProjectionRows(jdbc)
                    assertEquals(listOf(1L, 2L), rows.admissions)
                    assertEquals(listOf(1L, 2L), rows.matches)
                    assertTrue(rows.settlements.isEmpty())
                    assertEquals(listOf(1L, 2L, 3L, 4L), rows.ledger.map { it.getValue("sequence") })
                    val transactions = rows.ledger.flatMap { readRecoveryTransactions(it.getValue("transactions") as String) }
                    assertEquals(
                        listOf(
                            LedgerTransactionType.OPENING,
                            LedgerTransactionType.OPENING,
                            LedgerTransactionType.RESERVE,
                            LedgerTransactionType.RESERVE,
                        ),
                        transactions.map { it.transactionType },
                    )
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource(
        "BTC-KRW,  10000000000000000,     5000, 100033300, 499833500000, 499833500000, true",
        "PEPE-KRW,              6000, 83333334,      6003, 499833495999, 499833503999, true",
        "BTC-KRW,  10000000000000000,     5000, 100033300, 499833500000, 499833500000, false",
        "PEPE-KRW,              6000, 83333334,      6003, 499833495999, 499833503999, false",
    )
    fun `KRW 주문은 한도 미달을 거절하고 매칭 뒤 남은 최소 수량은 복원 후 한 번만 반환한다`(
        marketId: String,
        price: Long,
        filled: Long,
        hold: Long,
        buyerAfterCancel: Long,
        sellerProceeds: Long,
        snapshot: Boolean,
    ) {
        val markets = MarketConfigurationDatabase().use { db -> MarketSettingsLoader.load(db.register(MarketFixtures.krwRulesDocument)) }
        val entry = requireNotNull(markets[MarketId(marketId)])
        val asset = entry.market.baseAssetId.value
        val path = "/markets/$marketId/orders"
        val buy = orderBody("buyer", "BUY", quantity = filled + 1, price = price, sequence = 4)
        val sell = marketOrderBody("seller", "SELL", quantity = 1, sequence = 2)
        val belowMinimum = orderBody("buyer", "BUY", quantity = filled - 1, price = price)
        withTradingNodes(
            archiveQuery = true,
            sourceRestart = true,
            market = entry.market,
            feeRate = entry.feePolicySnapshot.feeRates.makerFeeRate,
            takerFeeRate = entry.feePolicySnapshot.feeRates.takerFeeRate,
            buyerOpeningAmount = 1_000_000_000_000,
            sellerOpeningAmount = filled + 1,
        ) { harness ->
            HttpClient.newHttpClient().use { http ->
                fun accept(
                    url: String,
                    request: String,
                ): String {
                    val reply = post(http, url, path, request)
                    assertEquals(202, reply.statusCode(), reply.body())
                    return json.readTree(reply.body()).path("orderId").asString()
                }

                fun reject(
                    url: String,
                    request: String,
                    reason: String,
                ) {
                    val response = post(http, url, path, request)
                    assertEquals(422, response.statusCode(), response.body())
                    assertEquals(reason, json.readTree(response.body()).path("reason").asString())
                }

                val (buyId, sellId) =
                    archiveBalanceWas(harness, run = 0).use { was ->
                        val url = wasUrl(was)
                        awaitBalance(http, url, "KRW", sequence = 2, available = 1_000_000_000_000, reserved = 0)
                        for (user in listOf("buyer", "seller")) {
                            val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                            assertEquals(200, epoch.statusCode(), epoch.body())
                        }
                        reject(url, belowMinimum, "ORDER_AMOUNT_OUT_OF_RANGE")
                        reject(url, orderBody("buyer", "BUY", filled, price = price + 1, sequence = 2), "UNREPRESENTABLE_RESERVATION")
                        val tooLarge = marketOrderBody("buyer", "BUY", quoteBudget = 100_000_000_000_000_001, sequence = 3)
                        reject(url, tooLarge, "ORDER_AMOUNT_OUT_OF_RANGE")
                        assertEquals(2, storedLedgerRows(harness).size)

                        val id = accept(url, buy)
                        awaitQuery(harness, http, url, id, "RESTING", 0, filled + 1, 0)
                        accept(url, orderBody("seller", "SELL", filled, price = price))
                        awaitQuery(harness, http, url, id, "PARTIALLY_FILLED", filled, 1, 0)
                        awaitBalance(http, url, "KRW", 5, buyerAfterCancel - hold, hold)
                        val terminatedId = accept(url, sell)
                        val ended = awaitMarketOrder(http, url, terminatedId, "APPLIED", 0, marketId)
                        assertEquals("ORDER_AMOUNT_OUT_OF_RANGE", ended.path("terminationReason").asString())
                        assertEquals(price, ended.path("referencePrice").longValue())
                        assertEquals(1L, ended.path("releasedAmount").longValue())
                        awaitBalance(http, url, asset, 7, 1, 0, "seller")
                        awaitBalance(http, url, "KRW", 7, sellerProceeds, 0, "seller")
                        if (snapshot) {
                            takeSnapshot(harness.fundsNode, harness.funds)
                            takeSnapshot(harness.matchingNode, harness.funds)
                        }
                        id to terminatedId
                    }

                val before = storedLedgerRows(harness)
                harness.funds.close()
                harness.fundsNode.close()
                harness.matchingNode.close()
                withRestartedTradingNodes(harness, expectedResultThrough = 3, expectSnapshot = snapshot) {
                    archiveBalanceWas(harness, run = 1).use { was ->
                        val url = wasUrl(was)
                        awaitBalance(http, url, "KRW", 7, buyerAfterCancel - hold, hold)
                        awaitQuery(harness, http, url, buyId, "PARTIALLY_FILLED", filled, 1, 0)
                        reject(url, belowMinimum, "ORDER_AMOUNT_OUT_OF_RANGE")
                        assertEquals(buyId, accept(url, buy))
                        assertEquals(sellId, accept(url, sell))
                        assertEquals(before, storedLedgerRows(harness))
                        val cancel = """{"userId":"buyer","channel":0,"epoch":1,"sequence":5,"expectedConfigurationVersion":1}"""
                        val cancelIds =
                            List(2) {
                                val response = post(http, url, "$path/$buyId/cancel", cancel)
                                assertEquals(202, response.statusCode(), response.body())
                                json.readTree(response.body()).path("cancelId").asString()
                            }
                        assertEquals(cancelIds.first(), cancelIds.last())
                        awaitQuery(harness, http, url, buyId, "CANCELLED", filled, 0, 1)
                        awaitBalance(http, url, "KRW", 8, buyerAfterCancel, 0)
                        awaitBalance(http, url, asset, 8, filled, 0)
                        val storedPolicy =
                            harness.database.jdbc().queryForObject(
                                "select configuration_payload -> 'contexts' -> cast(? as text) -> 'market' ->> 'initialOrderRules' " +
                                    "from order_query.feed_consumer",
                                String::class.java,
                                marketId,
                            )
                        assertEquals(entry.market.rules, PolicyCodec.decodeInitialRules(requireNotNull(storedPolicy).hexToByteArray()))
                        val rows = storedLedgerRows(harness)
                        assertEquals((1L..8L).toList(), rows.map { it.getValue("sequence") })
                        val ledger = rows.flatMap { readRecoveryTransactions(it.getValue("transactions") as String) }
                        assertEquals(1, ledger.count { it.transactionType == LedgerTransactionType.SETTLEMENT })
                        assertEquals(1, ledger.count { it.sourceEventId.startsWith("MARKET_ORDER_TERMINATED:") })
                        assertEquals(
                            hold,
                            ledger
                                .last()
                                .postings
                                .single { it.accountId == "USER:buyer:KRW:AVAILABLE" }
                                .amount.value,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `실제 HTTP 주문 단위 위반은 매수와 매도 모두 예약 전에 거절한다`() {
        val market =
            MarketDefinition(MarketId("BTC-USDT"), AssetId("BTC"), AssetId("USDT"), baseAssetScale = 2, priceTick = 25, quantityStep = 4)
        withTradingNodes(archiveQuery = true, market = market, sellerOpeningAmount = 200) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    val orderPath = "/markets/BTC-USDT/orders"
                    val jdbc = harness.database.jdbc()
                    awaitBalance(http, url, "USDT", sequence = 2, available = 1_000, reserved = 0, userId = "buyer")
                    awaitBalance(http, url, "BTC", sequence = 2, available = 200, reserved = 0, userId = "seller")
                    awaitOrderBook(http, url, through = 0)
                    val openingBalances = checkNotNull(harness.fundsSnapshot.get()).financial.balances
                    val openingLedger = storedLedgerRows(jdbc)
                    assertEquals(listOf(1L, 2L), openingLedger.map { it.getValue("sequence") })

                    val invalidOrders =
                        listOf(
                            101L to 100L, // 가격이 tick에 맞지 않는다.
                            150L to 2L, // 전체 대금은 정수지만 수량이 step에 맞지 않는다.
                            9_223_372_036_854_775_800L to 200L, // tick·step은 맞지만 대금이 Long 범위를 넘는다.
                        )
                    for ((user, side) in listOf("buyer" to "BUY", "seller" to "SELL")) {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                        for ((index, invalidOrder) in invalidOrders.withIndex()) {
                            val (price, quantity) = invalidOrder
                            val request = orderBody(user, side, quantity = quantity, price = price, sequence = index + 1L)
                            val response = post(http, url, orderPath, request)
                            val description = "$side $price × $quantity: ${response.body()}"
                            assertEquals(422, response.statusCode(), description)
                            val refusal = json.readTree(response.body())
                            assertEquals("REJECTED", refusal.path("status").asString(), description)
                            assertEquals("UNREPRESENTABLE_RESERVATION", refusal.path("reason").asString(), description)
                            assertFalse(refusal.hasNonNull("orderId"), description)
                            assertFalse(refusal.hasNonNull("admissionSequence"), description)
                            assertFalse(refusal.hasNonNull("marketAdmissionSequence"), description)
                        }
                    }

                    await("양쪽 사용자의 주문 단위 거절 여섯 건이 자금 엔진에 기록됨") {
                        val inbox =
                            harness.fundsSnapshot
                                .get()
                                ?.financial
                                ?.inbox
                        val channels = inbox?.channels.orEmpty()
                        channels.size == 2 && channels.all { it.processedThrough == invalidOrders.size.toLong() }
                    }
                    val afterRejections = checkNotNull(harness.fundsSnapshot.get())
                    val financial = afterRejections.financial
                    assertEquals(openingBalances, financial.balances)
                    assertTrue(financial.liveOrders.isEmpty())
                    assertEquals(0L, financial.lastAdmissionSequence)
                    assertEquals(
                        0L,
                        afterRejections.dispatch.streams
                            .single()
                            .issued,
                    )
                    awaitOrderBook(http, url, through = 0)
                    assertEquals(openingLedger, storedLedgerRows(jdbc))
                    assertTrue(jdbc.queryForList("select order_id from order_query.order_record").isEmpty())

                    val validBuy = orderBody("buyer", "BUY", quantity = 4, price = 100, sequence = 4)
                    val response = post(http, url, orderPath, validBuy)
                    assertEquals(202, response.statusCode(), response.body())
                    val receipt = json.readTree(response.body())
                    assertEquals("ACCEPTED", receipt.path("status").asString())
                    assertEquals(1L, receipt.path("admissionSequence").longValue())
                    assertEquals(1L, receipt.path("marketAdmissionSequence").longValue())
                    val orderId = receipt.path("orderId").asString()
                    assertTrue(orderId.isNotBlank(), response.body())
                    awaitQuery(harness, http, url, orderId, "RESTING", filled = 0, remaining = 4, cancelled = 0)
                    awaitOrderBook(http, url, through = 1, bidQuantity = 4)
                    awaitBalance(http, url, "USDT", sequence = 3, available = 996, reserved = 4, userId = "buyer")
                    awaitBalance(http, url, "BTC", sequence = 3, available = 200, reserved = 0, userId = "seller")
                    val reservation =
                        checkNotNull(harness.fundsSnapshot.get())
                            .financial.liveOrders
                            .single()
                            .reservation
                    assertEquals(orderId, reservation.orderId.value)
                    assertEquals(Amount(4), reservation.remainingAmount)

                    val rows = archiveProjectionRows(jdbc)
                    assertEquals(listOf(1L), rows.admissions)
                    assertEquals(listOf(1L), rows.matches)
                    assertTrue(rows.settlements.isEmpty())
                    assertEquals(openingLedger, rows.ledger.dropLast(1))
                    val reserve = readRecoveryTransactions(rows.ledger.last().getValue("transactions") as String).single()
                    assertEquals(LedgerTransactionType.RESERVE, reserve.transactionType)
                    assertEquals(listOf(Amount(4), Amount(4)), reserve.postings.map { it.amount })
                    assertEquals(listOf(mapOf("order_id" to orderId)), jdbc.queryForList("select order_id from order_query.order_record"))
                }
            }
        }
    }

    @Test
    fun `Archive 잔고는 미체결 매수 예약과 잔량 반환을 실제 HTTP로 확인한다`() {
        withTradingNodes(archiveQuery = true) { harness ->
            val pauseBalanceProjection = AtomicBoolean()
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, 0, pauseBalanceProjection).use { was ->
                    val url = wasUrl(was)
                    awaitBalance(http, url, "USDT", sequence = 2, available = 1_000, reserved = 0)
                    val invalid = getBalance(http, url, "A".repeat(257))
                    assertEquals(400, invalid.statusCode(), invalid.body())
                    val absent = getBalance(http, url, "BTC")
                    assertEquals(404, absent.statusCode(), absent.body())
                    val missing = json.readTree(absent.body())
                    assertEquals("BALANCE_NOT_FOUND", missing.path("code").asString())
                    assertEquals(2L, missing.path("asOfLedgerSequence").longValue())
                    assertFalse(missing.has("available"))
                    assertFalse(missing.has("reserved"))

                    val epoch = post(http, url, "/channels/0/epoch", """{"userId":"buyer","expectedEpoch":0}""")
                    assertEquals(200, epoch.statusCode(), epoch.body())
                    pauseBalanceProjection.set(true)
                    val orderId =
                        try {
                            submitWhileBalanceProjectionWaits(harness, http, url)
                        } finally {
                            pauseBalanceProjection.set(false)
                        }
                    awaitBalance(http, url, "USDT", sequence = 3, available = 700, reserved = 300)
                    awaitBalance(http, url, "BTC", sequence = 3, available = 0, reserved = 0)

                    val cancelPath = "/markets/BTC-USDT/orders/$orderId/cancel"
                    val cancelBody = """{"userId":"buyer","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}"""
                    harness.settlementGate.paused.set(true)
                    val cancelId =
                        try {
                            val cancel = post(http, url, cancelPath, cancelBody)
                            assertEquals(202, cancel.statusCode(), cancel.body())
                            awaitQuery(harness, http, url, orderId, "CANCELLED", 0, 0, 3, "PENDING", "RELEASE")
                            awaitBalance(http, url, "USDT", sequence = 3, available = 700, reserved = 300)
                            val receipt = json.readTree(cancel.body())
                            assertEquals("ACCEPTED", receipt.path("status").asString())
                            receipt.path("cancelId").asString().also { assertTrue(it.isNotBlank()) }
                        } finally {
                            harness.settlementGate.paused.set(false)
                        }
                    awaitQuery(harness, http, url, orderId, "CANCELLED", 0, 0, 3)
                    awaitBalance(http, url, "USDT", sequence = 4, available = 1_000, reserved = 0)

                    val repeated = post(http, url, cancelPath, cancelBody)
                    assertEquals(202, repeated.statusCode(), repeated.body())
                    val receipt = json.readTree(repeated.body())
                    assertEquals("ACCEPTED", receipt.path("status").asString())
                    assertEquals(cancelId, receipt.path("cancelId").asString())
                    awaitBalance(http, url, "USDT", sequence = 4, available = 1_000, reserved = 0)
                }

                verifyBalanceRecoveryAndFailure(harness, http)
            }
        }
    }

    @Test
    fun `미체결 매도는 소유자 취소에만 예약 전량을 한 번 반환한다`() {
        withTradingNodes(archiveQuery = true) { harness ->
            HttpClient.newHttpClient().use { http ->
                archiveBalanceWas(harness, run = 0, orderBookEnabled = true).use { was ->
                    val url = wasUrl(was)
                    val ordersPath = "/markets/BTC-USDT/orders"
                    val jdbc = harness.database.jdbc()
                    for (user in listOf("seller", "buyer")) {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                    }
                    val sell = post(http, url, ordersPath, orderBody("seller", "SELL", quantity = 2))
                    assertEquals(202, sell.statusCode(), sell.body())
                    val orderId = json.readTree(sell.body()).path("orderId").asString()
                    awaitQuery(harness, http, url, orderId, "RESTING", filled = 0, remaining = 2, cancelled = 0)
                    awaitOrderBook(http, url, through = 1, askQuantity = 2)
                    awaitBalance(http, url, "BTC", sequence = 3, available = 1, reserved = 2, userId = "seller")
                    val reserved = archiveProjectionRows(jdbc)

                    fun cancel(
                        user: String,
                        target: String,
                        sequence: Long,
                    ): HttpResponse<String> {
                        val body =
                            """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":1}"""
                        return post(http, url, "$ordersPath/$target/cancel", body)
                    }

                    fun assertNotActive(
                        user: String,
                        target: String,
                        sequence: Long,
                        dispatched: Long,
                    ) {
                        val response = cancel(user, target, sequence)
                        assertEquals(422, response.statusCode(), response.body())
                        val receipt = json.readTree(response.body())
                        assertEquals("REJECTED", receipt.path("status").asString(), response.body())
                        assertEquals("NOT_ACTIVE", receipt.path("reason").asString(), response.body())
                        assertEquals(target, receipt.path("orderId").asString())
                        assertFalse(receipt.hasNonNull("cancelId"), response.body())
                        await("$user 취소 거절 순번 $sequence 기록") {
                            val saved = harness.fundsSnapshot.get() ?: return@await false
                            val channels = saved.financial.inbox.channels
                            channels.any { channel ->
                                channel.userId.value == user && channel.cancelEntries.any { it.sequence == sequence }
                            }
                        }
                        val dispatch = checkNotNull(harness.fundsSnapshot.get()).dispatch
                        assertEquals(dispatched, dispatch.streams.single().issued)
                    }

                    assertNotActive("buyer", orderId, sequence = 1, dispatched = 1)
                    assertNotActive("seller", TradingIdentifiers.order(lineage, 2).value, sequence = 2, dispatched = 1)
                    awaitQuery(harness, http, url, orderId, "RESTING", filled = 0, remaining = 2, cancelled = 0)
                    awaitOrderBook(http, url, through = 1, askQuantity = 2)
                    awaitBalance(http, url, "BTC", sequence = 3, available = 1, reserved = 2, userId = "seller")
                    awaitBalance(http, url, "USDT", sequence = 3, available = 1_000, reserved = 0)
                    assertEquals(reserved, archiveProjectionRows(jdbc))

                    val cancellation = cancel("seller", orderId, sequence = 3)
                    assertEquals(202, cancellation.statusCode(), cancellation.body())
                    val accepted = json.readTree(cancellation.body())
                    assertEquals("ACCEPTED", accepted.path("status").asString())
                    assertEquals(TradingIdentifiers.cancel(lineage, 1), accepted.path("cancelId").asString())
                    awaitQuery(harness, http, url, orderId, "CANCELLED", filled = 0, remaining = 0, cancelled = 2)
                    awaitOrderBook(http, url, through = 2)
                    awaitBalance(http, url, "BTC", sequence = 4, available = 3, reserved = 0, userId = "seller")
                    val released = archiveProjectionRows(jdbc)
                    assertEquals(listOf(1L), released.admissions)
                    assertEquals(listOf(1L, 2L), released.matches)
                    assertTrue(released.settlements.isEmpty())
                    assertEquals(reserved.ledger, released.ledger.dropLast(1))
                    val release = readRecoveryTransactions(released.ledger.last().getValue("transactions") as String).single()
                    assertEquals(LedgerTransactionType.RELEASE, release.transactionType)
                    val btc = AssetId("BTC")
                    assertEquals(
                        listOf(
                            LedgerPosting("USER:seller:BTC:HOLD", btc, LedgerPostingSide.DEBIT, Amount(2)),
                            LedgerPosting("USER:seller:BTC:AVAILABLE", btc, LedgerPostingSide.CREDIT, Amount(2)),
                        ),
                        release.postings,
                    )

                    assertNotActive("seller", orderId, sequence = 4, dispatched = 2)
                    awaitQuery(harness, http, url, orderId, "CANCELLED", filled = 0, remaining = 0, cancelled = 2)
                    awaitOrderBook(http, url, through = 2)
                    awaitBalance(http, url, "BTC", sequence = 4, available = 3, reserved = 0, userId = "seller")
                    awaitBalance(http, url, "USDT", sequence = 4, available = 1_000, reserved = 0)
                    assertEquals(released, archiveProjectionRows(jdbc))
                }
            }
        }
    }

    @Test
    fun `Archive 잔고는 부분 체결과 잔량 반환 뒤 재시작에도 유지된다`() {
        withTradingNodes(archiveQuery = true) { harness ->
            val ordersPath = "/markets/BTC-USDT/orders"
            val jdbc = harness.database.jdbc()
            val namespace = "${lineage.high}:${lineage.low}"

            fun readLedgerRows() =
                jdbc.queryForList(
                    "select sequence, log_position, transactions::text from order_query.funds_ledger_batch " +
                        "where namespace = ? order by sequence",
                    namespace,
                )

            HttpClient.newHttpClient().use { http ->
                val finalLedgerRows =
                    archiveBalanceWas(harness, 0).use { was ->
                        val url = wasUrl(was)
                        awaitBalance(http, url, "USDT", sequence = 2, available = 1_000, reserved = 0, userId = "buyer")
                        awaitBalance(http, url, "BTC", sequence = 2, available = 3, reserved = 0, userId = "seller")
                        assertEquals(404, getBalance(http, url, "BTC", userId = "buyer").statusCode())
                        assertEquals(404, getBalance(http, url, "USDT", userId = "seller").statusCode())

                        for (userId in listOf("buyer", "seller")) {
                            val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$userId","expectedEpoch":0}""")
                            assertEquals(200, epoch.statusCode(), epoch.body())
                        }

                        val buy = post(http, url, ordersPath, orderBody("buyer", "BUY", quantity = 3))
                        assertEquals(202, buy.statusCode(), buy.body())
                        val buyOrderId = json.readTree(buy.body()).path("orderId").asString()
                        assertTrue(buyOrderId.isNotBlank(), buy.body())
                        awaitQuery(harness, http, url, buyOrderId, "RESTING", filled = 0, remaining = 3, cancelled = 0)
                        awaitBalance(http, url, "USDT", sequence = 3, available = 700, reserved = 300, userId = "buyer")
                        awaitBalance(http, url, "BTC", sequence = 3, available = 0, reserved = 0, userId = "buyer")
                        awaitBalance(http, url, "BTC", sequence = 3, available = 3, reserved = 0, userId = "seller")
                        val sellerQuote = getBalance(http, url, "USDT", userId = "seller")
                        assertEquals(404, sellerQuote.statusCode(), sellerQuote.body())
                        assertEquals(3L, json.readTree(sellerQuote.body()).path("asOfLedgerSequence").longValue())

                        harness.settlementGate.paused.set(true)
                        val sellOrderId =
                            try {
                                val sell = post(http, url, ordersPath, orderBody("seller", "SELL", quantity = 1))
                                assertEquals(202, sell.statusCode(), sell.body())
                                val orderId = json.readTree(sell.body()).path("orderId").asString()
                                assertTrue(orderId.isNotBlank(), sell.body())
                                awaitQuery(harness, http, url, buyOrderId, "PARTIALLY_FILLED", 1, 2, 0, "PENDING", "SETTLEMENT")
                                awaitQuery(harness, http, url, orderId, "FILLED", 1, 0, 0, "PENDING", "SETTLEMENT")
                                awaitBalance(http, url, "USDT", sequence = 4, available = 700, reserved = 300, userId = "buyer")
                                awaitBalance(http, url, "BTC", sequence = 4, available = 0, reserved = 0, userId = "buyer")
                                awaitBalance(http, url, "BTC", sequence = 4, available = 2, reserved = 1, userId = "seller")
                                awaitBalance(http, url, "USDT", sequence = 4, available = 0, reserved = 0, userId = "seller")
                                orderId
                            } finally {
                                harness.settlementGate.paused.set(false)
                            }
                        awaitQuery(harness, http, url, buyOrderId, "PARTIALLY_FILLED", filled = 1, remaining = 2, cancelled = 0)
                        awaitQuery(harness, http, url, sellOrderId, "FILLED", filled = 1, remaining = 0, cancelled = 0)
                        assertTradedBalances(http, url, jdbc, sequence = 5, buyerAvailable = 700, buyerReserved = 200)

                        val cancelPath = "$ordersPath/$buyOrderId/cancel"
                        val cancelBody = """{"userId":"buyer","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}"""
                        val firstCancel = post(http, url, cancelPath, cancelBody)
                        assertEquals(202, firstCancel.statusCode(), firstCancel.body())
                        val cancelReceipt = json.readTree(firstCancel.body())
                        assertEquals("ACCEPTED", cancelReceipt.path("status").asString(), firstCancel.body())
                        val cancelId = cancelReceipt.path("cancelId").asString()
                        assertTrue(cancelId.isNotBlank(), firstCancel.body())
                        awaitQuery(harness, http, url, buyOrderId, "CANCELLED", filled = 1, remaining = 0, cancelled = 2)
                        assertTradedBalances(http, url, jdbc, sequence = 6, buyerAvailable = 900, buyerReserved = 0)

                        val savedLedgerRows = readLedgerRows()
                        assertEquals((1L..6L).toList(), savedLedgerRows.map { row -> row.getValue("sequence") })
                        val transactions =
                            savedLedgerRows.flatMap { row ->
                                val payload = row.getValue("transactions") as String
                                readRecoveryTransactions(payload)
                            }
                        assertRecoveryLedgerTransactions(transactions)

                        val repeatedCancel = post(http, url, cancelPath, cancelBody)
                        assertEquals(202, repeatedCancel.statusCode(), repeatedCancel.body())
                        val repeatedReceipt = json.readTree(repeatedCancel.body())
                        assertEquals("ACCEPTED", repeatedReceipt.path("status").asString(), repeatedCancel.body())
                        assertEquals(cancelId, repeatedReceipt.path("cancelId").asString(), repeatedCancel.body())
                        assertTradedBalances(http, url, jdbc, sequence = 6, buyerAvailable = 900, buyerReserved = 0)
                        assertEquals(savedLedgerRows, readLedgerRows())
                        savedLedgerRows
                    }
                archiveBalanceWas(harness, 1).use { restarted ->
                    assertTradedBalances(http, wasUrl(restarted), jdbc, sequence = 6, buyerAvailable = 900, buyerReserved = 0)
                    assertEquals(finalLedgerRows, readLedgerRows())
                }
            }
        }
    }

    private fun assertTradedBalances(
        http: HttpClient,
        url: String,
        jdbc: JdbcTemplate,
        sequence: Long,
        buyerAvailable: Long,
        buyerReserved: Long,
    ) {
        val expected =
            listOf(
                Balance(UserId("buyer"), AssetId("BTC"), Amount(1), Amount(0)),
                Balance(UserId("buyer"), AssetId("USDT"), Amount(buyerAvailable), Amount(buyerReserved)),
                Balance(UserId("seller"), AssetId("BTC"), Amount(2), Amount(0)),
                Balance(UserId("seller"), AssetId("USDT"), Amount(100), Amount(0)),
            )
        for (balance in expected) {
            awaitBalance(
                http,
                url,
                balance.assetId.value,
                sequence = sequence,
                available = balance.available.value,
                reserved = balance.hold.value,
                userId = balance.userId.value,
            )
        }

        val namespace = "${lineage.high}:${lineage.low}"
        val storedBalances =
            jdbc.query(
                "select user_id, asset_id, available, reserved from order_query.balance_projection " +
                    "where namespace = ? order by user_id, asset_id",
                { row, _ ->
                    Balance(
                        UserId(row.getString("user_id")),
                        AssetId(row.getString("asset_id")),
                        Amount(row.getLong("available")),
                        Amount(row.getLong("reserved")),
                    )
                },
                namespace,
            )
        assertEquals(expected, storedBalances)
        val projectedThrough =
            jdbc.queryForObject(
                "select projected_through from order_query.balance_progress where namespace = ?",
                Long::class.java,
                namespace,
            )
        assertEquals(sequence, projectedThrough)
    }

    private fun verifyBalanceRecoveryAndFailure(
        harness: TradingHarness,
        http: HttpClient,
    ) {
        val jdbc = harness.database.jdbc()
        assertEquals("READY", jdbc.queryForObject("select lifecycle from order_query.query_progress", String::class.java))
        // 이전 WAS의 READY가 남아 있어도 새 WAS가 원본 검증을 커밋하기 전에는 금액을 내주지 않는다.
        withLockedQueryRow(jdbc, "select 1 from order_query.feed_consumer where namespace = '41:42' for update") { unlock ->
            val archiveWarnings = "--logging.level.${ArchiveOrderQueryFeedWorker::class.java.name}=WARN"
            archiveBalanceWas(harness, 1, extraArgs = arrayOf(archiveWarnings)).use { restarted ->
                val url = wasUrl(restarted)
                try {
                    awaitBalanceUnavailable(http, url, "QUERY_NOT_READY")
                } finally {
                    unlock()
                }
                awaitBalance(http, url, "USDT", sequence = 4, available = 1_000, reserved = 0)
                awaitBalance(http, url, "BTC", sequence = 4, available = 0, reserved = 0)
                assertEquals(4L, jdbc.queryForObject("select count(*) from order_query.funds_ledger_batch", Long::class.java))

                harness.database.whilePaused {
                    assertFailsWith<DataAccessException> { jdbc.queryForObject("select 1", Int::class.java) }
                    awaitBalanceUnavailable(http, url, "QUERY_UNAVAILABLE")
                }
                await("재개한 PostgreSQL에서 새 JDBC 연결과 조회를 할 수 있다") {
                    runCatching { jdbc.queryForObject("select 1", Int::class.java) }.getOrNull() == 1
                }
                val archive = restarted.getBean(ArchiveOrderQueryFeedWorker::class.java)
                awaitBalance(http, url, "USDT", sequence = 4, available = 1_000, reserved = 0, detail = {
                    val lifecycle =
                        runCatching {
                            jdbc.queryForObject("select lifecycle from order_query.query_progress", String::class.java)
                        }
                    "PostgreSQL 조회 상태=$lifecycle, Archive 잔고 상태=${archive.balanceStatus}"
                })
                verifyBalanceProjectionFailure(harness, http, url)
            }
        }
    }

    private fun verifyBalanceProjectionFailure(
        harness: TradingHarness,
        http: HttpClient,
        url: String,
    ) {
        val jdbc = harness.database.jdbc()
        jdbc.execute(
            """
            create function order_query.reject_test_balance_write() returns trigger language plpgsql as $$
            begin
                raise exception '시험 잔고 쓰기 거절' using errcode = '23514';
            end;
            $$
            """.trimIndent(),
        )
        jdbc.execute(
            """
            create trigger reject_test_balance_write before insert or update on order_query.balance_projection
            for each row execute function order_query.reject_test_balance_write()
            """.trimIndent(),
        )
        try {
            val first = post(http, url, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", 1, sequence = 3))
            assertEquals(202, first.statusCode(), first.body())
            awaitBalanceUnavailable(http, url, "QUERY_INCONSISTENT")

            val later = post(http, url, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", 1, sequence = 4))
            assertEquals(202, later.statusCode(), later.body())
            val laterOrder = json.readTree(later.body()).path("orderId").asString()
            awaitQuery(harness, http, url, laterOrder, "RESTING", 0, 1, 0)
            assertEquals(6L, jdbc.queryForObject("select count(*) from order_query.funds_ledger_batch", Long::class.java))
            assertEquals(4L, jdbc.queryForObject("select projected_through from order_query.balance_progress", Long::class.java))
            awaitBalanceUnavailable(http, url, "QUERY_INCONSISTENT")
        } finally {
            jdbc.execute("drop trigger reject_test_balance_write on order_query.balance_projection")
            jdbc.execute("drop function order_query.reject_test_balance_write()")
        }
    }

    private fun archiveBalanceWas(
        harness: TradingHarness,
        run: Int,
        pauseBalanceProjection: AtomicBoolean? = null,
        orderBookEnabled: Boolean = false,
        extraArgs: Array<String> = emptyArray(),
        candleRequestJdbcAttempts: AtomicInteger? = null,
    ): ConfigurableApplicationContext {
        val manifest = directory.resolve("manifest.bin")
        val settingsFiles =
            listOf(TradingServiceRole.FUNDS, TradingServiceRole.MATCHING).map { role ->
                val values = testSettings.settingsEnvironment(manifest, role, harness.basePort, archiveQuery = true)
                val file = directory.resolve("balance-${role.name.lowercase()}.properties")
                val properties = Properties()
                properties.putAll(values)
                Files.newOutputStream(file).use { output -> properties.store(output, null) }
                file
            }
        val args =
            wasArguments(harness, gatewayRoot = "balance-gateway-$run") +
                arrayOf(
                    "--exchange.order-query.source=archive",
                    "--exchange.order-query.consumer-id=balance-test",
                    "--exchange.order-query.archive-node-configs=${settingsFiles.joinToString(",")}",
                    "--exchange.order-query.order-book-enabled=$orderBookEnabled",
                    "--spring.datasource.hikari.connection-timeout=1500",
                    "--spring.datasource.hikari.validation-timeout=1000",
                )
        val builder = SpringApplicationBuilder(ExchangeCoreApplication::class.java)
        if (candleRequestJdbcAttempts != null) {
            builder.guardMarketDataJdbc(candleRequestJdbcAttempts) {
                val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request
                request?.method == "GET" && request.requestURI.endsWith("/candles")
            }
        }
        val was = builder.run(*args, *extraArgs)
        if (pauseBalanceProjection != null) {
            try {
                val projection = was.getBean(PostgresBalanceProjection::class.java) as Advised
                // 실제 Spring 빈의 트랜잭션 앞에서 시험 중인 잔고 쓰기만 보류한다.
                val pauseWrites =
                    MethodInterceptor { invocation ->
                        if (invocation.method.name == PostgresBalanceProjection::applyNextPage.name && pauseBalanceProjection.get()) {
                            false
                        } else {
                            invocation.proceed()
                        }
                    }
                projection.addAdvice(0, pauseWrites)
            } catch (failure: Throwable) {
                try {
                    was.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        }
        return was
    }

    private fun submitWhileBalanceProjectionWaits(
        harness: TradingHarness,
        http: HttpClient,
        url: String,
    ): String {
        val jdbc = harness.database.jdbc()
        val submitted = post(http, url, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", 3))
        assertEquals(202, submitted.statusCode(), submitted.body())
        await("잔고 반영을 보류해도 예약 원장은 커밋된다") {
            jdbc.queryForObject("select max(sequence) from order_query.funds_ledger_batch", Long::class.java) == 3L
        }
        val pending = getBalance(http, url, "USDT")
        assertEquals(202, pending.statusCode(), pending.body())
        val body = json.readTree(pending.body())
        assertEquals("QUERY_CATCHING_UP", body.path("code").asString())
        assertEquals(2L, body.path("projectedThroughLedgerSequence").longValue())
        assertEquals(3L, body.path("observedLedgerSequence").longValue())
        assertFalse(body.has("available"))
        assertFalse(body.has("reserved"))
        val orderId = json.readTree(submitted.body()).path("orderId").asString()
        assertTrue(orderId.isNotBlank())
        return orderId
    }

    private fun <T> withLockedQueryRow(
        jdbc: JdbcTemplate,
        sql: String,
        work: (() -> Unit) -> T,
    ): T =
        checkNotNull(jdbc.dataSource).connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement(sql).use { statement -> statement.executeQuery().use { assertTrue(it.next()) } }
                work(connection::rollback)
            } finally {
                connection.rollback()
            }
        }

    private fun awaitBalanceUnavailable(
        http: HttpClient,
        url: String,
        code: String,
    ) {
        var last: HttpResponse<String>? = null
        await("잔고 조회 불가 $code", { "마지막 응답 ${last?.statusCode()}: ${last?.body()}" }) {
            val response = getBalance(http, url, "USDT", timeout = Duration.ofSeconds(10))
            last = response
            val body = json.readTree(response.body())
            if (response.statusCode() != 503 || body.path("code").asString() != code) return@await false
            assertFalse(body.has("available"), response.body())
            assertFalse(body.has("reserved"), response.body())
            true
        }
    }

    private fun awaitBalance(
        http: HttpClient,
        url: String,
        asset: String,
        sequence: Long,
        available: Long,
        reserved: Long,
        userId: String = "buyer",
        detail: () -> String = { "" },
    ) {
        var last: HttpResponse<String>? = null
        await("$userId $asset 잔고 $available/$reserved, 원장 $sequence", {
            "마지막 응답 ${last?.statusCode()}: ${last?.body()} ${detail()}"
        }) {
            val response = getBalance(http, url, asset, userId = userId)
            last = response
            val body = json.readTree(response.body())
            response.statusCode() == 200 && body.path("code").asString() == "BALANCE_FOUND" &&
                body.path("userId").asString() == userId && body.path("assetId").asString() == asset &&
                body.path("asOfLedgerSequence").longValue() == sequence &&
                body.path("available").isIntegralNumber && body.path("available").longValue() == available &&
                body.path("reserved").isIntegralNumber && body.path("reserved").longValue() == reserved
        }
    }

    private fun getBalance(
        http: HttpClient,
        url: String,
        asset: String,
        timeout: Duration = Duration.ofSeconds(3),
        userId: String = "buyer",
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3/users/$userId/balances/$asset"))
                .timeout(timeout)
                .GET()
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `PostgreSQL이 멈춘 동안 실제 삼대삼 거래와 리더 교체를 이어가고 Archive에서 복구한다`(reporter: TestReporter) {
        val tradeCount = 8L
        val basePort = testSettings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val fees = MakerTakerFeeRates(makerFeeRate = FeeRate.ZERO, takerFeeRate = FeeRate.ZERO)
        val manifestFile = directory.resolve("archive-manifest.bin")
        Files.write(manifestFile, BoundedTradingStateCodec().encodeManifest(testSettings.manifest(fees, 8)))
        val batchEnabled = "SPLIT_TRANSFER_BATCH_ENABLED" to "true"
        val fundsEnvironment =
            testSettings.settingsEnvironment(manifestFile, TradingServiceRole.FUNDS, basePort, archiveQuery = true) + batchEnabled
        val matchingEnvironment =
            testSettings.settingsEnvironment(manifestFile, TradingServiceRole.MATCHING, basePort, archiveQuery = true) + batchEnabled
        val deliveryGate = ArchiveOrderDeliveryGate()
        val (funds, matching) =
            ArchiveReplayCluster.startBoth(
                SplitClusterSettings(fundsEnvironment).node(),
                SplitClusterSettings(matchingEnvironment).node(),
                deliveryGate,
            )
        funds.use {
            matching.use {
                OrderQueryTestDatabase(socketTimeoutSeconds = 2).use { database ->
                    val settingsFiles =
                        writeArchiveMemberProperties(funds, fundsEnvironment) + writeArchiveMemberProperties(matching, matchingEnvironment)
                    MediaDriver
                        .launch(
                            MediaDriver
                                .Context()
                                .aeronDirectoryName(directory.resolve("archive-mode-client").toString())
                                .dirDeleteOnShutdown(true)
                                .threadingMode(ThreadingMode.SHARED),
                        ).use { driver ->
                            val fundsEndpoint = prepareArchiveTrading(driver, funds, matching, tradeCount)
                            HttpClient.newHttpClient().use { http ->
                                verifyArchiveOutage(
                                    database,
                                    funds,
                                    matching,
                                    fundsEndpoint,
                                    settingsFiles,
                                    http,
                                    tradeCount,
                                    basePort,
                                    deliveryGate,
                                    reporter,
                                )
                            }
                        }
                }
            }
        }
    }

    private fun prepareArchiveTrading(
        driver: MediaDriver,
        funds: ArchiveReplayCluster,
        matching: ArchiveReplayCluster,
        tradeCount: Long,
    ): SplitOrderDeliveryEndpoint {
        fun endpoint(
            cluster: ArchiveReplayCluster,
            ingress: String,
        ) = SplitOrderDeliveryEndpoint(driver.aeronDirectoryName(), ingress, "127.0.0.1:0", cluster.settings.clusterId, 2)
        val fundsEndpoint = endpoint(funds, funds.settings.fundsIngressEndpoints)
        val matchingEndpoint = endpoint(matching, matching.settings.matchingIngressEndpoints)
        val initialize = SplitOrderDeliveryCommand.InitializeRole(funds.settings.configuration.topologySha256)
        SplitOrderDeliveryClient(matchingEndpoint, 10_000).use { client ->
            assertEquals("INITIALIZED", client.request(initialize).code)
        }
        SplitOrderDeliveryClient(fundsEndpoint, 10_000).use { client ->
            assertEquals("INITIALIZED", client.request(initialize).code)
            val openingBalances =
                listOf(
                    Triple("buyer", "USDT", tradeCount * 100 + 500),
                    Triple("seller", "BTC", tradeCount + 1),
                )
            for ((user, asset, amount) in openingBalances) {
                val opening = OpeningBalance("archive-mode-$user", UserId(user), AssetId(asset), Amount(amount))
                val payload = DevelopmentBalanceCommandPayload(opening, "archive-mode-$user", Instant.EPOCH)
                val command = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))
                assertEquals("PREPARED", client.request(command).code)
            }
        }
        return fundsEndpoint
    }

    private fun writeArchiveMemberProperties(
        cluster: ArchiveReplayCluster,
        environment: Map<String, String>,
    ): List<Path> =
        cluster.memberSettings.map { member ->
            val transport = member.transport
            val values =
                environment +
                    mapOf(
                        "SPLIT_FUNDS_INGRESS" to member.fundsIngressEndpoints,
                        "SPLIT_MATCHING_INGRESS" to member.matchingIngressEndpoints,
                        "FUNDING_RUN_ROOT" to transport.runRoot.toString(),
                        "FUNDING_BASE_PORT" to transport.basePort.toString(),
                        "FUNDING_MEMBER_ID" to transport.memberId.toString(),
                        "FUNDING_MEMBERS" to transport.members,
                    )
            val path = directory.resolve("archive-${member.role.name.lowercase()}-${transport.memberId}.properties")
            Files.newOutputStream(path).use { output -> Properties().apply { putAll(values) }.store(output, null) }
            path
        }

    private fun verifyArchiveOutage(
        database: OrderQueryTestDatabase,
        funds: ArchiveReplayCluster,
        matching: ArchiveReplayCluster,
        fundsEndpoint: SplitOrderDeliveryEndpoint,
        settingsFiles: List<Path>,
        http: HttpClient,
        tradeCount: Long,
        basePort: Int,
        deliveryGate: ArchiveOrderDeliveryGate,
        reporter: TestReporter,
    ) {
        fun openWas(run: Int): ConfigurableApplicationContext {
            val properties =
                database.properties +
                    mapOf(
                        "exchange.order-query.supported-markets" to "BTC-USDT",
                        "exchange.order-query.source" to "archive",
                        "exchange.order-query.consumer-id" to "archive-outage",
                        "exchange.order-query.archive-node-configs" to settingsFiles.joinToString(","),
                        "exchange.order-query.order-book-enabled" to "true",
                        "TRADING_GATEWAY_RUN_ROOT" to directory.resolve("archive-gateway-$run").toString(),
                        "TRADING_GATEWAY_INGRESS_ENDPOINTS" to funds.settings.fundsIngressEndpoints,
                        "TRADING_GATEWAY_EGRESS_ENDPOINT" to "127.0.0.1:${basePort + 32 + run}",
                        "server.port" to "0",
                        "spring.main.banner-mode" to "off",
                        "logging.level.root" to "ERROR",
                    )
            return SpringApplicationBuilder(ExchangeCoreApplication::class.java)
                .run(*properties.map { "--${it.key}=${it.value}" }.toTypedArray())
        }

        val jdbc = database.jdbc()
        val sellerOrder = TradingIdentifiers.order(lineage, 1).value
        val filledThrough = tradeCount + 1
        val admissionThrough = filledThrough + 3
        val bookThrough = admissionThrough + 1
        val ledgerThrough = 2 * tradeCount + 8

        fun awaitSaved(
            url: String,
            state: String,
            filled: Long,
            ledgerCount: Long,
        ) {
            var lastResponse: HttpResponse<String>? = null
            await("Archive 주문 $sellerOrder 조회 $state", { "마지막 응답 ${lastResponse?.statusCode()} ${lastResponse?.body()}" }) {
                val response = getQuery(http, url, sellerOrder)
                lastResponse = response
                response.statusCode() == 200 &&
                    json.readTree(response.body()).let {
                        it.path("state").asString() == state && it.path("financialStatus").asString() == "APPLIED" &&
                            it.path("filledQuantity").longValue() == filled
                    }
            }
            await("Archive 원장 ${ledgerCount}개 반영") {
                jdbc.queryForObject("select count(*) from order_query.funds_ledger_batch", Long::class.java) == ledgerCount
            }
        }

        openWas(0).use { was ->
            val url = wasUrl(was)
            for (user in listOf("buyer", "seller")) {
                val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                assertEquals(200, epoch.statusCode(), epoch.body())
            }
            val orderPath = "/markets/BTC-USDT/orders"
            val seller = post(http, url, orderPath, orderBody("seller", "SELL", tradeCount))
            assertEquals(202, seller.statusCode(), seller.body())
            awaitSaved(url, "RESTING", 0, 3)
            awaitOrderBook(http, url, through = 1, askQuantity = tradeCount)

            database.whilePaused {
                assertFailsWith<DataAccessException> { jdbc.queryForObject("select 1", Long::class.java) }

                fun admitBuyer(sequence: Long): JsonNode {
                    val response = post(http, url, orderPath, orderBody("buyer", "BUY", 1, sequence = sequence))
                    assertEquals(202, response.statusCode(), response.body())
                    val receipt = json.readTree(response.body())
                    assertEquals(sequence + 1, receipt.path("admissionSequence").longValue())
                    return receipt
                }
                val half = tradeCount / 2
                val firstBuyer =
                    deliveryGate.whilePaused {
                        val receipt = admitBuyer(1)
                        for (sequence in 2L..half) admitBuyer(sequence)
                        receipt
                    }
                awaitArchiveSettlement(fundsEndpoint, half + 1)
                awaitOrderBook(http, url, through = half + 1, askQuantity = tradeCount - half)

                val oldLeader = matching.awaitLeader()
                matching.stopLeader(oldLeader)
                val newLeader = matching.awaitLeader(after = oldLeader)
                reporter.publishEntry("매칭 리더와 임기", "${oldLeader.memberId}/${oldLeader.term} → ${newLeader.memberId}/${newLeader.term}")

                for (sequence in half + 1..tradeCount) admitBuyer(sequence)
                assertEquals(firstBuyer.path("orderId"), admitBuyer(1).path("orderId"))
                awaitArchiveSettlement(fundsEndpoint, filledThrough)
                awaitOrderBook(http, url, through = filledThrough)
                verifyArchivedBidDepth(http, url, tradeCount)
                awaitArchiveSettlement(fundsEndpoint, admissionThrough)
                reporter.publishEntry("공개 매수호가", "100의 잔량 5 → 4 → 2, 마지막 반영 순번 $bookThrough")
                val matchingEndpoint =
                    fundsEndpoint.copy(
                        ingressEndpoints = matching.settings.matchingIngressEndpoints,
                        clusterId = matching.settings.clusterId,
                    )
                for (endpoint in listOf(fundsEndpoint, matchingEndpoint)) {
                    OrderQuerySourceClient(endpoint, 10_000).use { source ->
                        val disabled = source.request(OrderQuerySourceCommand.Describe)
                        assertEquals("DISABLED", disabled.code)
                        assertTrue(disabled.progress.isEmpty())
                        assertNull(disabled.ledgerProgress)
                    }
                }
                assertFailsWith<DataAccessException> { jdbc.queryForObject("select 1", Long::class.java) }
            }
            awaitSaved(url, "FILLED", tradeCount, ledgerThrough)
            await("취소 결과까지 Archive 조회에 반영") {
                jdbc.queryForObject(
                    "select settlement_through from order_query.feed_stream where market_id = 'BTC-USDT'",
                    Long::class.java,
                ) == bookThrough
            }
        }

        val saved = archiveProjectionRows(jdbc)
        assertEquals((1L..admissionThrough).toList(), saved.admissions)
        assertEquals((1L..bookThrough).toList(), saved.matches)
        assertEquals((2L..filledThrough).toList() + admissionThrough, saved.settlements.map { it.getValue("result_sequence") })
        val settlementIds = saved.settlements.mapTo(hashSetOf()) { it.getValue("settlement_id") }
        assertEquals(tradeCount.toInt() + 1, settlementIds.size)
        for ((index, settlement) in saved.settlements.take(tradeCount.toInt()).withIndex()) {
            assertEquals(sellerOrder, settlement.getValue("maker_order_id"))
            assertEquals(TradingIdentifiers.order(lineage, index + 2L).value, settlement.getValue("taker_order_id"))
            assertEquals(100L, settlement.getValue("price"))
            assertEquals(1L, settlement.getValue("quantity"))
        }
        val bookSettlement = saved.settlements.last()
        assertEquals(TradingIdentifiers.order(lineage, filledThrough + 1).value, bookSettlement.getValue("maker_order_id"))
        assertEquals(TradingIdentifiers.order(lineage, admissionThrough).value, bookSettlement.getValue("taker_order_id"))
        assertEquals(100L, bookSettlement.getValue("price"))
        assertEquals(1L, bookSettlement.getValue("quantity"))
        assertEquals((1L..ledgerThrough).toList(), saved.ledger.map { it.getValue("sequence") })
        val appliedPositions = saved.ledger.mapTo(hashSetOf()) { it.getValue("log_position") }
        assertTrue(appliedPositions.size < saved.ledger.size, "묶음 정산으로 같은 로그 위치의 원장이 저장되어야 한다")
        assertArchiveTransferFrames(funds)
        assertArchiveTransferFrames(matching)
        val transactions = saved.ledger.flatMap { readRecoveryTransactions(it.getValue("transactions") as String) }
        assertEquals(
            mapOf(
                LedgerTransactionType.OPENING to 2,
                LedgerTransactionType.RESERVE to tradeCount.toInt() + 4,
                LedgerTransactionType.SETTLEMENT to tradeCount.toInt() + 1,
                LedgerTransactionType.RELEASE to 1,
            ),
            transactions.groupingBy { it.transactionType }.eachCount(),
        )
        assertEquals(transactions.size, transactions.map { it.ledgerTransactionId }.toSet().size)

        funds.assertHealthy()
        matching.assertHealthy()
        funds.close()
        matching.close()
        funds.reopen().use { restartedFunds ->
            matching.reopen().use { restartedMatching ->
                restartedFunds.awaitLeader()
                restartedMatching.awaitLeader()
                awaitArchiveSettlement(fundsEndpoint, admissionThrough)
                openWas(1).use { was ->
                    val url = wasUrl(was)
                    awaitOrderBook(http, url, through = bookThrough, bidQuantity = 2)
                    awaitSaved(url, "FILLED", tradeCount, ledgerThrough)
                    assertEquals(saved, archiveProjectionRows(jdbc))
                }
                restartedFunds.assertHealthy()
                restartedMatching.assertHealthy()
            }
        }
    }

    private fun verifyArchivedBidDepth(
        http: HttpClient,
        url: String,
        previousTrades: Long,
    ) {
        val previousThrough = previousTrades + 1
        val orderPath = "/markets/BTC-USDT/orders"

        fun place(
            user: String,
            side: String,
            quantity: Long,
            sequence: Long,
        ): JsonNode {
            val response = post(http, url, orderPath, orderBody(user, side, quantity, sequence = sequence))
            assertEquals(202, response.statusCode(), response.body())
            return json.readTree(response.body())
        }

        val firstBid = place("buyer", "BUY", 3, previousTrades + 1)
        assertEquals(TradingIdentifiers.order(lineage, previousThrough + 1).value, firstBid.path("orderId").asString())
        val secondBid = place("buyer", "BUY", 2, previousTrades + 2)
        val secondOrderId = secondBid.path("orderId").asString()
        assertEquals(TradingIdentifiers.order(lineage, previousThrough + 2).value, secondOrderId)
        awaitOrderBook(http, url, through = previousThrough + 2, bidQuantity = 5)

        place("seller", "SELL", 1, sequence = 2)
        awaitOrderBook(http, url, through = previousThrough + 3, bidQuantity = 4)

        val cancelPath = "$orderPath/$secondOrderId/cancel"
        val cancelBody =
            """{"userId":"buyer","channel":0,"epoch":1,"sequence":${previousTrades + 3},"expectedConfigurationVersion":1}"""
        val cancelled = post(http, url, cancelPath, cancelBody)
        assertEquals(202, cancelled.statusCode(), cancelled.body())
        val receipt = json.readTree(cancelled.body())
        assertEquals("ACCEPTED", receipt.path("status").asString())
        assertEquals(secondOrderId, receipt.path("orderId").asString())
        awaitOrderBook(http, url, through = previousThrough + 4, bidQuantity = 2)

        val repeated = post(http, url, cancelPath, cancelBody)
        assertEquals(202, repeated.statusCode(), repeated.body())
        val repeatedReceipt = json.readTree(repeated.body())
        assertEquals("ACCEPTED", repeatedReceipt.path("status").asString())
        assertEquals(secondOrderId, repeatedReceipt.path("orderId").asString())
        assertEquals(TradingIdentifiers.cancel(lineage, 1), receipt.path("cancelId").asString())
        assertEquals(receipt.path("cancelId"), repeatedReceipt.path("cancelId"))
        awaitOrderBook(http, url, through = previousThrough + 4, bidQuantity = 2)
    }

    private fun awaitOrderBook(
        http: HttpClient,
        url: String,
        through: Long,
        bidQuantity: Long? = null,
        askQuantity: Long? = null,
        bidPrice: Long = 100,
        askPrice: Long = 100,
    ) {
        val request =
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3/markets/BTC-USDT/order-book"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build()
        val emptyLevels = json.readTree("[]")
        val bids = bidQuantity?.let { json.readTree("""[{"price":$bidPrice,"quantity":"$it"}]""") } ?: emptyLevels
        val asks = askQuantity?.let { json.readTree("""[{"price":$askPrice,"quantity":"$it"}]""") } ?: emptyLevels
        var lastResponse: HttpResponse<String>? = null
        await("공개 주문장 반영 순번 $through", { "마지막 응답 ${lastResponse?.statusCode()}: ${lastResponse?.body()}" }) {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            lastResponse = response
            if (response.statusCode() != 200) return@await false
            val screen = json.readTree(response.body())
            screen.path("code").asString() == "ORDER_BOOK_FOUND" &&
                screen.path("marketId").asString() == "BTC-USDT" &&
                screen.path("asOfMatchingResultSequence").longValue() == through &&
                screen.path("bids") == bids && screen.path("asks") == asks
        }
    }

    private fun assertArchiveTransferFrames(cluster: ArchiveReplayCluster) {
        val settings = cluster.settings
        val members =
            cluster.memberSettings.map { member ->
                val transport = member.transport
                SplitArchiveMember(transport.memberId, transport.driverDirectory, transport.clusterDirectory)
            }
        val orderCodec = SplitOrderDeliveryCodec(2)
        val resultCodec = SplitResultDeliveryCodec(2)
        val entries = mutableListOf<Int>()
        val orders = settings.role == TradingServiceRole.MATCHING
        val schema = if (orders) 88 else 89
        val schemaOffset = if (orders) 4 else 0
        AeronSplitArchiveSource(members, settings.clusterId, settings.configuration.resultTopologySha256).use { source ->
            var position = 0L
            await("${settings.role} Archive의 단건 및 묶음 전송") {
                val replayed =
                    source.read(position) { frame ->
                        if (UnsafeBuffer(frame.bytes).getShort(schemaOffset, ByteOrder.LITTLE_ENDIAN).toInt() == schema) {
                            if (orders) {
                                when (val command = orderCodec.decode(frame.bytes).command) {
                                    is SplitOrderDeliveryCommand.Apply -> entries.add(1)
                                    is SplitOrderDeliveryCommand.ApplyBatch -> entries.add(command.inputs.size)
                                    else -> Unit
                                }
                            } else {
                                when (val command = resultCodec.decode(frame.bytes).command) {
                                    is SplitResultDeliveryCommand.Apply -> entries.add(1)
                                    is SplitResultDeliveryCommand.ApplyBatch -> entries.add(command.results.size)
                                    else -> Unit
                                }
                            }
                        }
                    }
                position = replayed.position
                replayed.caughtUp
            }
        }
        assertTrue(1 in entries && entries.any { it > 1 }, "${settings.role} Archive 전송 크기: $entries")
    }

    private data class ArchiveProjectionRows(
        val receipts: List<Map<String, Any?>>,
        val settlements: List<Map<String, Any?>>,
        val ledger: List<Map<String, Any?>>,
    ) {
        val admissions: List<Any?> get() = sourceSequences("ADMISSION")
        val matches: List<Any?> get() = sourceSequences("MATCHING")

        private fun sourceSequences(kind: String): List<Any?> =
            receipts.filter { it.getValue("source_kind") == kind }.map { it.getValue("source_sequence") }
    }

    private fun archiveProjectionRows(jdbc: JdbcTemplate): ArchiveProjectionRows =
        ArchiveProjectionRows(
            receipts =
                jdbc.queryForList(
                    """
                    select source_kind, source_sequence, first_revision, encode(canonical_payload, 'hex') as payload
                    from order_query.source_receipt order by source_kind, source_sequence
                    """.trimIndent(),
                ),
            settlements = jdbc.queryForList("select * from order_query.settlement_transaction order by result_sequence"),
            ledger = storedLedgerRows(jdbc),
        )

    private fun awaitArchiveSettlement(
        endpoint: SplitOrderDeliveryEndpoint,
        through: Long,
    ) {
        SplitOrderDeliveryClient(endpoint, 10_000).use { client ->
            val progress = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)
            await("실제 자금 클러스터의 $through 순번 정산") {
                val reply = client.request(progress)
                reply.control
                    ?.markets
                    ?.single()
                    ?.executedThrough == through
            }
        }
    }

    @Test
    fun `프로필 없는 제품 WAS의 주문이 자금과 매칭을 거치고 같은 WAS 조회는 미준비를 반환한다`() {
        withTradingNodes { harness ->
            val fundsSnapshot = harness.fundsSnapshot
            SpringApplicationBuilder(ExchangeCoreApplication::class.java).run(*wasArguments(harness)).use { context ->
                assertTrue(context.environment.activeProfiles.isEmpty())
                val url = "http://127.0.0.1:${(context as ServletWebServerApplicationContext).webServer!!.port}"
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().use { http ->
                    for (user in listOf("seller", "buyer")) {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                        assertEquals(1L, json.readTree(epoch.body()).path("epoch").longValue())
                    }
                    val seller =
                        post(
                            http,
                            url,
                            "/markets/BTC-USDT/orders",
                            orderBody("seller", "SELL", 3),
                        )
                    assertEquals(202, seller.statusCode(), seller.body())
                    val body = orderBody("buyer", "BUY", 3)
                    val accepted = post(http, url, "/markets/BTC-USDT/orders", body)
                    assertEquals(202, accepted.statusCode(), accepted.body())
                    val receipt = json.readTree(accepted.body())
                    val orderId = TradingIdentifiers.order(lineage, 2).value
                    assertEquals(orderId, receipt.path("orderId").asString())
                    assertEquals(2L, receipt.path("admissionSequence").longValue())
                    assertEquals("LOCAL_QUORUM", receipt.path("protection").asString())
                    val repeated = post(http, url, "/markets/BTC-USDT/orders", body)
                    assertEquals(202, repeated.statusCode(), repeated.body())
                    assertEquals(orderId, json.readTree(repeated.body()).path("orderId").asString())
                    assertEquals(2L, json.readTree(repeated.body()).path("admissionSequence").longValue())

                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (fundsSnapshot
                            .get()
                            ?.financial
                            ?.markets
                            ?.single()
                            ?.executedThrough != 2L &&
                        System.nanoTime() - deadline < 0
                    ) {
                        Thread.sleep(10)
                    }
                    val settled = checkNotNull(fundsSnapshot.get()).financial
                    assertEquals(2L, settled.markets.single().executedThrough, "실제 체결 결과가 자금 노드까지 돌아와야 한다")
                    assertTrue(settled.liveOrders.isEmpty(), "전량 체결된 두 주문의 예약이 모두 종료되어야 한다")
                    val balances = settled.balances.associateBy { it.userId.value to it.assetId.value }
                    assertEquals(
                        Balance(UserId("buyer"), AssetId("USDT"), Amount(700), Amount(0)),
                        balances[
                            "buyer" to
                                "USDT",
                        ],
                    )
                    assertEquals(
                        Balance(UserId("buyer"), AssetId("BTC"), Amount(3), Amount(0)),
                        balances[
                            "buyer" to
                                "BTC",
                        ],
                    )
                    assertEquals(
                        Balance(UserId("seller"), AssetId("BTC"), Amount(0), Amount(0)),
                        balances[
                            "seller" to
                                "BTC",
                        ],
                    )
                    assertEquals(
                        Balance(UserId("seller"), AssetId("USDT"), Amount(300), Amount(0)),
                        balances[
                            "seller" to
                                "USDT",
                        ],
                    )
                    val ack = post(http, url, "/channels/0/ack", """{"userId":"buyer","epoch":1,"through":1}""")
                    assertEquals(200, ack.statusCode(), ack.body())
                    assertEquals(1L, json.readTree(ack.body()).path("retiredThrough").longValue())
                    val query =
                        http.send(
                            HttpRequest
                                .newBuilder(
                                    URI.create("$url/api/trading/v3/markets/BTC-USDT/orders/$orderId"),
                                ).GET()
                                .build(),
                            HttpResponse.BodyHandlers.ofString(),
                        )
                    assertEquals(503, query.statusCode(), query.body())
                    assertEquals("QUERY_NOT_READY", json.readTree(query.body()).path("code").asString())
                }
            }
        }
    }

    @Test
    fun `실제 부분 체결과 잔량 취소를 같은 WAS에서 조회하고 DB 원본과 ACK 뒤 WAS 재시작에도 유지한다`() {
        withTradingNodes("query-test") { harness ->
            val sellerOrderId = TradingIdentifiers.order(lineage, 1).value
            val buyerOrderId = TradingIdentifiers.order(lineage, 2).value
            var finalRevision = 0L

            fun runWas(first: Boolean) {
                val gatewayRoot = if (first) "gateway" else "gateway-restart"
                val args = wasArguments(harness, true, gatewayRoot)
                SpringApplicationBuilder(ExchangeCoreApplication::class.java).run(*args).use { context ->
                    assertTrue(context.environment.activeProfiles.isEmpty())
                    val url = "http://127.0.0.1:${(context as ServletWebServerApplicationContext).webServer!!.port}"
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().use { http ->
                        if (first) {
                            for (user in listOf("seller", "buyer")) {
                                val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                                assertEquals(200, epoch.statusCode(), epoch.body())
                            }
                            val seller = post(http, url, "/markets/BTC-USDT/orders", orderBody("seller", "SELL", 3))
                            assertEquals(202, seller.statusCode(), seller.body())
                            assertEquals(sellerOrderId, json.readTree(seller.body()).path("orderId").asString())
                            awaitQuery(harness, http, url, sellerOrderId, "RESTING", 0, 3, 0)

                            harness.settlementGate.paused.set(true)
                            val buyerBody = orderBody("buyer", "BUY", 1)
                            val buyer = post(http, url, "/markets/BTC-USDT/orders", buyerBody)
                            assertEquals(202, buyer.statusCode(), buyer.body())
                            assertEquals(buyerOrderId, json.readTree(buyer.body()).path("orderId").asString())
                            val repeated = post(http, url, "/markets/BTC-USDT/orders", buyerBody)
                            assertEquals(202, repeated.statusCode(), repeated.body())
                            assertEquals(buyerOrderId, json.readTree(repeated.body()).path("orderId").asString())
                            awaitQuery(harness, http, url, sellerOrderId, "PARTIALLY_FILLED", 1, 2, 0, "PENDING", "SETTLEMENT")
                            awaitQuery(harness, http, url, buyerOrderId, "FILLED", 1, 0, 0, "PENDING", "SETTLEMENT")
                            assertEquals(
                                1L,
                                harness.fundsSnapshot
                                    .get()
                                    ?.results
                                    ?.streams
                                    ?.single()
                                    ?.resultThrough,
                            )
                            harness.settlementGate.paused.set(false)
                            awaitQuery(harness, http, url, sellerOrderId, "PARTIALLY_FILLED", 1, 2, 0)
                            awaitQuery(harness, http, url, buyerOrderId, "FILLED", 1, 0, 0)

                            harness.settlementGate.paused.set(true)
                            verifyCancellationResponses(http, url, sellerOrderId, buyerOrderId)
                            awaitQuery(harness, http, url, sellerOrderId, "CANCELLED", 1, 0, 2, "PENDING", "RELEASE")
                            val pendingRelease = checkNotNull(harness.fundsSnapshot.get())
                            assertEquals(2L, checkNotNull(pendingRelease.results).streams.single().resultThrough)
                            val sellerBalances =
                                pendingRelease.financial.balances
                                    .filter { it.userId.value == "seller" }
                                    .associateBy { it.assetId }
                            val btc = AssetId("BTC")
                            val usdt = AssetId("USDT")
                            assertEquals(Balance(UserId("seller"), btc, Amount(0), Amount(2)), sellerBalances[btc])
                            assertEquals(Balance(UserId("seller"), usdt, Amount(100), Amount(0)), sellerBalances[usdt])
                            assertEquals(1L, pendingRelease.lastCancellationSequence)
                            harness.settlementGate.paused.set(false)
                        }
                        val seller = awaitQuery(harness, http, url, sellerOrderId, "CANCELLED", 1, 0, 2)
                        awaitQuery(harness, http, url, buyerOrderId, "FILLED", 1, 0, 0)
                        val revision = json.readTree(seller.body()).path("appliedRevision").longValue()
                        if (first) finalRevision = revision else assertEquals(finalRevision, revision)
                        assertEquals(2L, json.readTree(seller.body()).path("coveredAdmissionSequence").longValue())
                        if (first) {
                            // 수집 작업이 살아 있는 동안 DB 저장 뒤 두 소스 ACK의 확정·회수까지 기다린다.
                            OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { source ->
                                await("조회 원본의 확정 ACK") {
                                    harness.funds.poll()
                                    val matching = source.request(OrderQuerySourceCommand.Describe)
                                    matching.code == "DESCRIBED" && matching.progress.single().retiredThrough == 3L &&
                                        harness.fundsSnapshot
                                            .get()
                                            ?.queryAdmissions
                                            ?.retiredThrough == 2L
                                }
                            }
                        }
                    }
                }
            }

            runWas(true)
            val settled = checkNotNull(harness.fundsSnapshot.get())
            assertFinalBalances(settled)
            assertEquals(3L, checkNotNull(settled.results).streams.single().resultThrough)
            assertEquals(2L, settled.financial.lastAdmissionSequence)
            assertEquals(1L, settled.lastCancellationSequence)
            assertTrue(settled.financial.liveOrders.isEmpty())
            val jdbc = harness.database.jdbc()
            assertEquals(5L, jdbc.queryForObject("select count(*) from order_query.source_receipt", Long::class.java))
            assertEquals(
                2L,
                jdbc.queryForObject("select count(*) from order_query.source_receipt where source_kind = 'ADMISSION'", Long::class.java),
            )
            assertEquals(
                3L,
                jdbc.queryForObject("select count(*) from order_query.source_receipt where source_kind = 'MATCHING'", Long::class.java),
            )
            assertEquals(
                5L,
                jdbc.queryForObject(
                    "select count(*) from order_query.source_receipt where octet_length(canonical_payload) > 0",
                    Long::class.java,
                ),
            )

            runWas(false)
            val resumed = checkNotNull(harness.fundsSnapshot.get())
            assertFinalBalances(resumed)
            assertEquals(settled.financial.balances, resumed.financial.balances)
            assertEquals(3L, checkNotNull(resumed.results).streams.single().resultThrough)
            assertEquals(5L, jdbc.queryForObject("select count(*) from order_query.source_receipt", Long::class.java))
        }
    }

    @Test
    fun `체결 정산 기록을 PostgreSQL에 한 번 저장한다`() {
        val market = MarketId("BTC-USDT")
        val buyer = UserId("buyer")
        val usdt = AssetId("USDT")
        withTradingNodes("query-test", feeRate = FeeRate(10_000), takerFeeRate = FeeRate(20_000), persistSettlements = true) { harness ->
            val committed = CountDownLatch(1)
            val committedFact = AtomicReference<SettlementFact>()
            val actualStore = AtomicReference<OrderQueryFeedStore>()
            queryWas(harness, decorate = { store ->
                actualStore.set(store)
                object : OrderQueryFeedStore by store {
                    // 이 시험은 한 정산 결과의 커밋 전후를 직접 관측한다.
                    override fun applySettlementPage(
                        facts: List<SettlementFact>,
                        expected: ArchiveWritePosition?,
                    ): Long {
                        check(expected == null)
                        return facts.map(::applySettlement).last()
                    }

                    override fun applySettlement(fact: SettlementFact): Long {
                        val through = store.applySettlement(fact)
                        if (fact.fills.isNotEmpty() && committedFact.compareAndSet(null, fact)) {
                            harness.sourceReplies.pauseDescriptions.set(true)
                            committed.countDown()
                            error("시험에서 PostgreSQL 커밋 확인만 유실시킨다")
                        }
                        return through
                    }
                }
            }).use { context ->
                val jdbc = harness.database.jdbc()
                val url = wasUrl(context)
                HttpClient.newHttpClient().use { http ->
                    awaitEmptyReady(harness, http, url)
                    val sellId = json.readTree(submitSeller(http, url, quantity = 1).body()).path("orderId").asString()
                    awaitQuery(harness, http, url, sellId, "RESTING", 0, 1, 0)

                    harness.settlementGate.paused.set(true)
                    val buyId: String
                    try {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"buyer","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                        val buy = post(http, url, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", quantity = 1, price = 150))
                        assertEquals(202, buy.statusCode(), buy.body())
                        buyId = json.readTree(buy.body()).path("orderId").asString()
                        val expectedReservation = Balance(buyer, usdt, Amount(847), Amount(153))
                        await("매수 대금 153 예약", { describeFunds(harness.fundsSnapshot.get()) }) {
                            val financial = harness.fundsSnapshot.get()?.financial
                            financial != null && expectedReservation in financial.balances
                        }
                        val reserved = checkNotNull(harness.fundsSnapshot.get())
                        assertTrue(reserved.financial.feeRevenueByAsset.isEmpty())
                        assertEquals(0L, jdbc.queryForObject("select count(*) from order_query.settlement_transaction", Long::class.java))
                    } finally {
                        harness.settlementGate.paused.set(false)
                    }

                    assertTrue(committed.await(15, TimeUnit.SECONDS), "PostgreSQL에 첫 정산이 커밋되어야 한다")
                    val first = checkNotNull(harness.fundsSnapshot.get())
                    val original = checkNotNull(first.results).receipts.single { it.result.resultSequence == 2L }.result
                    assertFinalBalances(first, buyerQuote = 898, sellerQuote = 99)
                    assertTrue(first.financial.liveOrders.isEmpty())
                    assertEquals(mapOf(usdt to BigInteger.valueOf(3)), first.financial.feeRevenueByAsset)
                    val pendingExport = first.querySettlements.getValue(market)
                    assertTrue(pendingExport.retiredThrough < 2)
                    assertEquals(2L, pendingExport.entries.last().resultSequence)
                    OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                        val reply = matching.request(OrderQuerySourceCommand.Describe)
                        val matchingProgress = reply.progress.single { it.market == market.value }
                        assertEquals(2L, matchingProgress.issued)
                        assertTrue(matchingProgress.retiredThrough < 2)
                    }

                    val ledgerSql = "select * from order_query.settlement_transaction"
                    val postingsSql = "select * from order_query.settlement_posting order by posting_sequence"
                    val ledger = jdbc.queryForList(ledgerSql).single()
                    val postings = jdbc.queryForList(postingsSql)
                    val fact = checkNotNull(committedFact.get())
                    val settlement = fact.fills.single().transaction
                    assertEquals("SETTLEMENT", ledger["transaction_type"])
                    assertEquals(settlement.ledgerTransactionId, ledger["settlement_id"])
                    assertEquals(settlement.occurredAt, (ledger["occurred_at"] as Timestamp).toInstant())
                    assertEquals(listOf(sellId, buyId), listOf(ledger["maker_order_id"], ledger["taker_order_id"]))
                    val tradeColumns = listOf("result_sequence", "price", "quantity", "maker_fee", "taker_fee")
                    assertEquals(listOf(2L, 100L, 1L, 1L, 2L), tradeColumns.map { ledger[it] })
                    assertEquals(
                        listOf(
                            listOf("USER:seller:BTC:HOLD", "BTC", "DEBIT", 1L),
                            listOf("USER:seller:USDT:AVAILABLE", "USDT", "CREDIT", 99L),
                            listOf("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 1L),
                            listOf("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 102L),
                            listOf("USER:buyer:USDT:HOLD", "USDT", "DEBIT", 51L),
                            listOf("USER:buyer:USDT:AVAILABLE", "USDT", "CREDIT", 51L),
                            listOf("USER:buyer:BTC:AVAILABLE", "BTC", "CREDIT", 1L),
                            listOf("SYSTEM:USDT:FEE_REVENUE", "USDT", "CREDIT", 2L),
                        ),
                        postings.map { posting -> listOf("account_id", "asset_id", "side", "amount").map { posting[it] } },
                    )
                    assertEquals(2L, jdbc.queryForObject("select settlement_through from order_query.feed_stream", Long::class.java))
                    assertEquals(2L, actualStore.get().applySettlement(fact), "동일한 확정 분개를 DB에 다시 적용한다")

                    harness.sourceReplies.dropNextSettlementAck.set(true)
                    harness.sourceReplies.pauseDescriptions.set(false)
                    assertTrue(harness.sourceReplies.dropped.await(15, TimeUnit.SECONDS), "자금 ACK 적용 후 응답을 유실시켜야 한다")
                    val acknowledgedFunds = checkNotNull(harness.fundsSnapshot.get())
                    assertEquals(2L, acknowledgedFunds.querySettlements.getValue(market).retiredThrough)
                    OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                        val reply = matching.request(OrderQuerySourceCommand.Describe)
                        assertTrue(reply.progress.single { it.market == market.value }.retiredThrough < 2L)
                    }
                    harness.sourceReplies.pauseDescriptions.set(false)
                    awaitQuery(harness, http, url, buyId, "FILLED", 1, 0, 0)
                    OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                        await("매칭 조회 원본 회수") {
                            val described = matching.request(OrderQuerySourceCommand.Describe)
                            described.progress.singleOrNull { it.market == market.value }?.retiredThrough == 2L
                        }
                    }
                    DevelopmentSplitResultDeliveryClient(harness.fundsEndpoint, 10_000).use { funds ->
                        assertEquals("DUPLICATE", funds.request(SplitResultDeliveryCommand.Apply(original)).code)
                    }
                    OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                        // 같은 서비스 스레드의 재전송 callback과 상태 캡처가 끝날 때까지 기다린다.
                        assertEquals("DESCRIBED", funds.request(OrderQuerySourceCommand.Describe).code)
                    }
                    val replayed = checkNotNull(harness.fundsSnapshot.get())
                    assertEquals(first.financial.balances, replayed.financial.balances)
                    assertEquals(first.financial.liveOrders, replayed.financial.liveOrders)
                    assertEquals(first.financial.feeRevenueByAsset, replayed.financial.feeRevenueByAsset)
                    assertEquals(2L, checkNotNull(replayed.results).streams.single().resultThrough)
                    val exported = replayed.querySettlements.getValue(market)
                    assertEquals(2L, exported.retiredThrough)
                    assertTrue(exported.entries.isEmpty())
                    assertEquals(listOf(ledger), jdbc.queryForList(ledgerSql))
                    assertEquals(postings, jdbc.queryForList(postingsSql))
                }
            }
        }
    }

    @Test
    fun `같은 지정가 매수 주문이 첫 체결 뒤 남은 수량까지 실제 HTTP로 체결된다`() {
        val buyer = UserId("buyer")
        val seller = UserId("seller")
        val btc = AssetId("BTC")
        val usdt = AssetId("USDT")
        val ordersPath = "/markets/BTC-USDT/orders"
        withTradingNodes(consumerId = "query-test", feeRate = FeeRate(10_000), takerFeeRate = FeeRate(20_000)) { harness ->
            SpringApplicationBuilder(ExchangeCoreApplication::class.java).run(*wasArguments(harness, queryEnabled = true)).use { context ->
                val url = wasUrl(context)
                HttpClient.newHttpClient().use { http ->
                    awaitEmptyReady(harness, http, url)
                    val firstSale = submitSeller(http, url, quantity = 1)
                    val firstSaleId = json.readTree(firstSale.body()).path("orderId").asString()
                    val resting = awaitQuery(harness, http, url, firstSaleId, "RESTING", filled = 0, remaining = 1, cancelled = 0)

                    val restingFunds = checkNotNull(harness.fundsSnapshot.get()) { resting.body() }
                    val restingDetail = "GET ${resting.body()}, ${describeFunds(restingFunds)}"
                    val fundedBalances =
                        restingFunds.financial.balances
                            .filter { balance -> !balance.available.isZero() || !balance.hold.isZero() }
                            .toSet()
                    assertEquals(
                        setOf(Balance(buyer, usdt, Amount(1_000), Amount.ZERO), Balance(seller, btc, Amount(2), Amount(1))),
                        fundedBalances,
                        restingDetail,
                    )
                    assertTrue(restingFunds.financial.feeRevenueByAsset.isEmpty(), restingDetail)

                    val buyerEpoch = post(http, url, "/channels/0/epoch", """{"userId":"buyer","expectedEpoch":0}""")
                    assertEquals(200, buyerEpoch.statusCode(), buyerEpoch.body())
                    val buy = post(http, url, ordersPath, orderBody("buyer", "BUY", quantity = 3))
                    assertEquals(202, buy.statusCode(), buy.body())
                    val buyReceipt = json.readTree(buy.body())
                    assertEquals("ACCEPTED", buyReceipt.path("status").asString())
                    val buyId = buyReceipt.path("orderId").asString()
                    val buyAdmission = buyReceipt.path("admissionSequence").longValue()

                    val partial = awaitQuery(harness, http, url, buyId, "PARTIALLY_FILLED", filled = 1, remaining = 2, cancelled = 0)
                    val partialOrder = json.readTree(partial.body())
                    val partialFunds = checkNotNull(harness.fundsSnapshot.get()) { partial.body() }
                    val partialDetail = "GET ${partial.body()}, ${describeFunds(partialFunds)}"
                    assertEquals(buyId, partialOrder.path("orderId").asString(), partialDetail)
                    assertEquals(3L, partialOrder.path("initialQuantity").longValue(), partialDetail)
                    assertEquals(0L, partialOrder.path("cancelledQuantity").longValue(-1), partialDetail)
                    assertEquals(0L, partialOrder.path("notExecutedQuantity").longValue(-1), partialDetail)
                    assertEquals(2L, partialOrder.path("lastAffectedResultSequence").longValue(), partialDetail)
                    val partialResults = checkNotNull(partialFunds.results) { partialDetail }
                    assertEquals(2L, partialResults.streams.singleOrNull()?.resultThrough, partialDetail)
                    assertEquals(
                        setOf(
                            Balance(buyer, usdt, Amount(694), Amount(204)),
                            Balance(buyer, btc, Amount(1), Amount.ZERO),
                            Balance(seller, usdt, Amount(99), Amount.ZERO),
                            Balance(seller, btc, Amount(2), Amount.ZERO),
                        ),
                        partialFunds.financial.balances.toSet(),
                        partialDetail,
                    )
                    assertEquals(1, partialFunds.financial.liveOrders.size, partialDetail)
                    val liveBuy = partialFunds.financial.liveOrders.single()
                    val reservation = liveBuy.reservation
                    assertEquals(buyId, reservation.orderId.value, partialDetail)
                    assertEquals(Amount(306), reservation.reservedAmount, partialDetail)
                    assertEquals(Amount(6), reservation.initialFeeReserveAmount, partialDetail)
                    assertEquals(Quantity(2), reservation.remainingQuantity, partialDetail)
                    assertEquals(Amount(204), reservation.remainingAmount, partialDetail)
                    assertEquals(Amount(4), reservation.remainingFeeReserveAmount, partialDetail)
                    assertEquals(mapOf(usdt to BigInteger.valueOf(3)), partialFunds.financial.feeRevenueByAsset, partialDetail)

                    val followUp = post(http, url, ordersPath, orderBody("seller", "SELL", quantity = 2, sequence = 2))
                    assertEquals(202, followUp.statusCode(), followUp.body())
                    val followUpReceipt = json.readTree(followUp.body())
                    assertEquals("ACCEPTED", followUpReceipt.path("status").asString())
                    val followUpSaleId = followUpReceipt.path("orderId").asString()
                    assertTrue(followUpSaleId.isNotEmpty() && followUpSaleId != firstSaleId)

                    val full = awaitQuery(harness, http, url, buyId, "FILLED", filled = 3, remaining = 0, cancelled = 0)
                    val fullOrder = json.readTree(full.body())
                    val fullFunds = checkNotNull(harness.fundsSnapshot.get()) { full.body() }
                    val fullDetail = "GET ${full.body()}, ${describeFunds(fullFunds)}"
                    assertEquals(buyId, fullOrder.path("orderId").asString(), fullDetail)
                    assertEquals(buyAdmission, fullOrder.path("admissionSequence").longValue(), fullDetail)
                    assertEquals(3L, fullOrder.path("initialQuantity").longValue(), fullDetail)
                    assertEquals(0L, fullOrder.path("remainingQuantity").longValue(-1), fullDetail)
                    assertEquals(0L, fullOrder.path("cancelledQuantity").longValue(-1), fullDetail)
                    assertEquals(0L, fullOrder.path("notExecutedQuantity").longValue(-1), fullDetail)
                    assertEquals(3L, fullOrder.path("lastAffectedResultSequence").longValue(), fullDetail)
                    val appliedResults = checkNotNull(fullFunds.results) { fullDetail }
                    assertEquals(3L, appliedResults.streams.singleOrNull()?.resultThrough, fullDetail)
                    assertTrue(fullFunds.financial.liveOrders.isEmpty(), fullDetail)
                    assertEquals(
                        setOf(
                            Balance(buyer, usdt, Amount(696), Amount.ZERO),
                            Balance(buyer, btc, Amount(3), Amount.ZERO),
                            Balance(seller, usdt, Amount(295), Amount.ZERO),
                            Balance(seller, btc, Amount.ZERO, Amount.ZERO),
                        ),
                        fullFunds.financial.balances.toSet(),
                        fullDetail,
                    )
                    assertEquals(mapOf(usdt to BigInteger.valueOf(9)), fullFunds.financial.feeRevenueByAsset, fullDetail)

                    val trades = appliedResults.receipts.flatMap { it.result.events }.filterIsInstance<TradeExecuted>()
                    assertEquals(2, trades.size, fullDetail)
                    val (firstTrade, secondTrade) = trades
                    assertEquals(firstSaleId, firstTrade.makerOrderId.value, fullDetail)
                    assertEquals(buyId, firstTrade.takerOrderId.value, fullDetail)
                    assertEquals(Price(100), firstTrade.price, fullDetail)
                    assertEquals(Quantity(1), firstTrade.quantity, fullDetail)
                    assertEquals(buyId, secondTrade.makerOrderId.value, fullDetail)
                    assertEquals(followUpSaleId, secondTrade.takerOrderId.value, fullDetail)
                    assertEquals(Price(100), secondTrade.price, fullDetail)
                    assertEquals(Quantity(2), secondTrade.quantity, fullDetail)
                }
            }
        }
    }

    @Test
    fun `주문별 체결 조회는 양쪽 주문과 정산 저장 상태를 연결한다`() =
        verifyFillFees(
            makerFeeRate = FeeRate(10_000),
            takerFeeRate = FeeRate(20_000),
            first = FillFees(buyer = 2, seller = 1),
            followUp = FillFees(buyer = 2, seller = 4),
            buyerTotal = 4,
        )

    @Test
    fun `주문별 체결 수수료는 확정 0과 수수료 이월을 표시한다`() =
        verifyFillFees(
            makerFeeRate = FeeRate(4_000),
            takerFeeRate = FeeRate(6_000),
            first = FillFees(buyer = 0, seller = 0),
            // 매수의 첫 0.6과 후속 0.84가 합쳐져 1을 실제 청구한다.
            followUp = FillFees(buyer = 1, seller = 1),
            buyerTotal = 1,
        )

    private fun verifyFillFees(
        makerFeeRate: FeeRate,
        takerFeeRate: FeeRate,
        first: FillFees,
        followUp: FillFees,
        buyerTotal: Long,
    ) {
        withTradingNodes("query-test", feeRate = makerFeeRate, takerFeeRate = takerFeeRate, persistSettlements = true) { harness ->
            val firstCommit = CallbackGate()
            val followUpCommit = CallbackGate()
            queryWas(harness, decorate = { store ->
                object : OrderQueryFeedStore by store {
                    // 이 시험은 한 정산 결과의 커밋 전후를 직접 관측한다.
                    override fun applySettlementPage(
                        facts: List<SettlementFact>,
                        expected: ArchiveWritePosition?,
                    ): Long {
                        check(expected == null)
                        return facts.map(::applySettlement).last()
                    }

                    override fun applySettlement(fact: SettlementFact): Long {
                        // 매칭 및 자금 반영 뒤, 실제 PostgreSQL 트랜잭션 시작 전에 정산 저장만 기다린다.
                        when (fact.resultSequence) {
                            2L -> firstCommit.pause()
                            3L -> followUpCommit.pause()
                        }
                        return store.applySettlement(fact)
                    }
                }
            }).use { context ->
                try {
                    val url = wasUrl(context)
                    val jdbc = harness.database.jdbc()
                    val positions = "select matching_through, financial_through, settlement_through from order_query.feed_stream"
                    val settlementIds = "select settlement_id from order_query.settlement_transaction order by result_sequence"

                    fun assertStoredProgress(
                        appliedThrough: Long,
                        storedThrough: Long,
                        vararg storedIds: String,
                    ) {
                        val progress = jdbc.queryForMap(positions)
                        assertEquals(appliedThrough, progress["matching_through"])
                        assertEquals(appliedThrough, progress["financial_through"])
                        assertEquals(storedThrough, progress["settlement_through"])
                        assertEquals(storedIds.toList(), jdbc.queryForList(settlementIds, String::class.java))
                    }

                    fun assertStoredFees(
                        tradeId: String,
                        makerFee: Long,
                        takerFee: Long,
                    ) {
                        val settlement =
                            jdbc.queryForMap(
                                "select maker_fee, taker_fee, quote_asset_id from order_query.settlement_transaction where settlement_id = ?",
                                tradeId,
                            )
                        assertEquals(makerFee, settlement["maker_fee"])
                        assertEquals(takerFee, settlement["taker_fee"])
                        assertEquals("USDT", settlement["quote_asset_id"])
                        val postedFees =
                            jdbc.queryForList(
                                """
                                select amount from order_query.settlement_posting where settlement_id = ?
                                    and account_id = 'SYSTEM:USDT:FEE_REVENUE' and asset_id = 'USDT' and side = 'CREDIT'
                                order by amount
                                """.trimIndent(),
                                Long::class.java,
                                tradeId,
                            )
                        assertEquals(listOf(makerFee, takerFee).filter { it > 0 }.sorted(), postedFees)
                    }

                    HttpClient.newHttpClient().use { http ->
                        fun assertFills(
                            orderId: String,
                            settledTotal: JsonNode?,
                            vararg expectedFills: HttpOrderFill,
                        ) {
                            val actual = readOrderFills(http, url, orderId)
                            assertEquals(expectedFills.toList(), actual.fills)
                            assertEquals(settledTotal, actual.settledFeeTotal)
                            assertTrue(actual.nextCursor.isNull)
                        }

                        fun assertLatestTrade(
                            settledThrough: Long,
                            expectedPrice: Long = 100,
                            expectedQuantity: Long? = null,
                        ): JsonNode {
                            val response = getLatestSettledTrade(http, url)
                            assertEquals(200, response.statusCode(), response.body())
                            val body = json.readTree(response.body())
                            assertEquals(setOf("code", "marketId", "asOfSettlementResultSequence", "trade"), body.propertyNames().toSet())
                            assertEquals("BTC-USDT", body.path("marketId").asString())
                            val sequence = body.path("asOfSettlementResultSequence")
                            assertTrue(sequence.isIntegralNumber, response.body())
                            assertEquals(settledThrough, sequence.longValue())

                            val trade = body.path("trade")
                            if (expectedQuantity == null) {
                                assertEquals("NO_SETTLED_TRADE_AS_OF", body.path("code").asString())
                                assertTrue(trade.isNull, response.body())
                            } else {
                                assertEquals("LATEST_SETTLED_TRADE", body.path("code").asString())
                                assertEquals(setOf("price", "quantity", "settledAt"), trade.propertyNames().toSet())
                                assertEquals(expectedPrice, trade.path("price").longValue())
                                assertEquals(expectedQuantity, trade.path("quantity").longValue())
                            }
                            return trade
                        }

                        fun assertSettlementTime(
                            tradeId: String,
                            trade: JsonNode,
                        ) {
                            val storedTime =
                                jdbc.queryForObject(
                                    "select occurred_at from order_query.settlement_transaction where settlement_id = ?",
                                    Timestamp::class.java,
                                    tradeId,
                                )
                            assertEquals(storedTime?.toInstant(), Instant.parse(trade.path("settledAt").asString()))
                        }

                        awaitEmptyReady(harness, http, url)
                        assertLatestTrade(settledThrough = 0)
                        val firstSale = submitSeller(http, url, quantity = 1)
                        val firstSaleId = json.readTree(firstSale.body()).path("orderId").asString()
                        awaitQuery(harness, http, url, firstSaleId, "RESTING", filled = 0, remaining = 1, cancelled = 0)
                        assertFills(firstSaleId, settledTotal = null)
                        assertTrue(jdbc.queryForList(settlementIds, String::class.java).isEmpty())

                        val buyerEpoch = post(http, url, "/channels/0/epoch", """{"userId":"buyer","expectedEpoch":0}""")
                        assertEquals(200, buyerEpoch.statusCode(), buyerEpoch.body())
                        // 첫 체결은 기존 매도 주문의 100, 후속 체결은 남은 매수 주문의 105에 체결된다.
                        val buy = post(http, url, "/markets/BTC-USDT/orders", orderBody("buyer", "BUY", quantity = 3, price = 105))
                        assertEquals(202, buy.statusCode(), buy.body())
                        val buyId = json.readTree(buy.body()).path("orderId").asString()
                        assertTrue(firstCommit.reached.await(10, TimeUnit.SECONDS), "첫 체결이 정산 분개 저장 직전까지 진행해야 한다")
                        awaitQuery(harness, http, url, buyId, "PARTIALLY_FILLED", filled = 1, remaining = 2, cancelled = 0)
                        assertStoredProgress(appliedThrough = 2, storedThrough = 1)
                        assertLatestTrade(settledThrough = 1)
                        assertCommittedChart(http, url, through = 1, volume = 0)

                        val firstPendingResponse = readOrderFills(http, url, buyId)
                        assertNull(firstPendingResponse.settledFeeTotal)
                        val firstPending = firstPendingResponse.fills.single()
                        assertEquals(HttpOrderFill(firstPending.tradeId, 100, 1, "TAKER", "PENDING"), firstPending)
                        assertFills(firstSaleId, null, firstPending.copy(role = "MAKER"))

                        firstCommit.release.countDown()
                        await("첫 체결의 정산 분개 커밋") { jdbc.queryForMap(positions)["settlement_through"] == 2L }
                        val firstBuyerFee = usdtFee(first.buyer)
                        val firstSellerFee = usdtFee(first.seller)
                        val firstCompleted = firstPending.copy(settlementStatus = "COMPLETED", chargedFee = firstBuyerFee)
                        assertStoredProgress(2, 2, firstCompleted.tradeId)
                        assertStoredFees(firstCompleted.tradeId, makerFee = first.seller, takerFee = first.buyer)
                        val firstSettledTrade = assertLatestTrade(settledThrough = 2, expectedQuantity = 1)
                        assertSettlementTime(firstCompleted.tradeId, firstSettledTrade)
                        assertCommittedChart(http, url, through = 2, volume = 1, closingPrice = 100)
                        assertFills(buyId, firstBuyerFee, firstCompleted)
                        assertFills(firstSaleId, firstSellerFee, firstCompleted.copy(role = "MAKER", chargedFee = firstSellerFee))

                        val followUpOrder = orderBody("seller", "SELL", quantity = 2, sequence = 2)
                        val followUpSale = post(http, url, "/markets/BTC-USDT/orders", followUpOrder)
                        assertEquals(202, followUpSale.statusCode(), followUpSale.body())
                        val followUpSaleId = json.readTree(followUpSale.body()).path("orderId").asString()
                        assertTrue(followUpCommit.reached.await(10, TimeUnit.SECONDS), "후속 체결이 정산 분개 저장 직전까지 진행해야 한다")
                        awaitQuery(harness, http, url, buyId, "FILLED", filled = 3, remaining = 0, cancelled = 0)
                        assertStoredProgress(3, 2, firstCompleted.tradeId)
                        assertEquals(firstSettledTrade, assertLatestTrade(settledThrough = 2, expectedQuantity = 1))
                        assertCommittedChart(http, url, through = 2, volume = 1, closingPrice = 100)

                        val pendingResponse = readOrderFills(http, url, buyId)
                        assertEquals(firstBuyerFee, pendingResponse.settledFeeTotal)
                        val pendingFills = pendingResponse.fills
                        assertEquals(2, pendingFills.size)
                        assertEquals(firstCompleted, pendingFills.first())
                        val followUpPending = pendingFills.last()
                        assertTrue(followUpPending.tradeId != firstCompleted.tradeId)
                        assertEquals(HttpOrderFill(followUpPending.tradeId, 105, 2, "MAKER", "PENDING"), followUpPending)
                        assertFills(followUpSaleId, null, followUpPending.copy(role = "TAKER"))

                        followUpCommit.release.countDown()
                        await("후속 체결의 정산 분개 커밋") { jdbc.queryForMap(positions)["settlement_through"] == 3L }
                        val followUpBuyerFee = usdtFee(followUp.buyer)
                        val followUpSellerFee = usdtFee(followUp.seller)
                        val buyerSettledTotal = usdtFee(buyerTotal)
                        val followUpCompleted = followUpPending.copy(settlementStatus = "COMPLETED", chargedFee = followUpBuyerFee)
                        assertStoredProgress(3, 3, firstCompleted.tradeId, followUpCompleted.tradeId)
                        assertStoredFees(followUpCompleted.tradeId, makerFee = followUp.buyer, takerFee = followUp.seller)
                        val latestSettledTrade = assertLatestTrade(settledThrough = 3, expectedPrice = 105, expectedQuantity = 2)
                        assertSettlementTime(followUpCompleted.tradeId, latestSettledTrade)
                        assertCommittedChart(http, url, through = 3, volume = 3, closingPrice = 105)
                        assertFills(buyId, buyerSettledTotal, firstCompleted, followUpCompleted)
                        assertFills(firstSaleId, firstSellerFee, firstCompleted.copy(role = "MAKER", chargedFee = firstSellerFee))
                        val followUpSellerFill = followUpCompleted.copy(role = "TAKER", chargedFee = followUpSellerFee)
                        assertFills(followUpSaleId, followUpSellerFee, followUpSellerFill)

                        val firstPage = readOrderFills(http, url, buyId, "?limit=1")
                        assertEquals(listOf(firstCompleted), firstPage.fills)
                        assertEquals(buyerSettledTotal, firstPage.settledFeeTotal)
                        assertTrue(firstPage.nextCursor.isObject)
                        val resultSequence = firstPage.nextCursor.path("resultSequence").longValue()
                        val engineSequence = firstPage.nextCursor.path("engineSequence").longValue()
                        val cursorQuery = "?limit=1&afterResultSequence=$resultSequence&afterEngineSequence=$engineSequence"
                        val nextPage = readOrderFills(http, url, buyId, cursorQuery)
                        assertEquals(listOf(followUpCompleted), nextPage.fills)
                        assertEquals(buyerSettledTotal, nextPage.settledFeeTotal)
                        assertTrue(nextPage.nextCursor.isNull)

                        val sourceEventId =
                            jdbc.queryForObject(
                                "select source_event_id from order_query.settlement_transaction where settlement_id = ?",
                                String::class.java,
                                followUpCompleted.tradeId,
                            )
                        val changeSource = "update order_query.settlement_transaction set source_event_id = ? where settlement_id = ?"
                        try {
                            assertEquals(1, jdbc.update(changeSource, "incorrect-source", followUpCompleted.tradeId))
                            val inconsistent = getOrderFills(http, url, buyId)
                            assertEquals(503, inconsistent.statusCode(), inconsistent.body())
                            assertEquals("QUERY_INCONSISTENT", json.readTree(inconsistent.body()).path("code").asString())
                        } finally {
                            jdbc.update(changeSource, sourceEventId, followUpCompleted.tradeId)
                        }

                        // 실제 SQL 오류가 발생해도 체결 조회의 오류 응답을 유지한다.
                        jdbc.execute("alter table order_query.settlement_transaction rename to unavailable_settlement_transaction")
                        try {
                            val unavailable = getOrderFills(http, url, buyId)
                            assertEquals(503, unavailable.statusCode(), unavailable.body())
                            assertEquals("QUERY_UNAVAILABLE", json.readTree(unavailable.body()).path("code").asString())
                        } finally {
                            jdbc.execute("alter table order_query.unavailable_settlement_transaction rename to settlement_transaction")
                        }
                        assertFills(buyId, buyerSettledTotal, firstCompleted, followUpCompleted)
                    }
                } finally {
                    firstCommit.release.countDown()
                    followUpCommit.release.countDown()
                }
            }
        }
    }

    private data class FillFees(
        val buyer: Long,
        val seller: Long,
    )

    private data class HttpOrderFill(
        val tradeId: String,
        val price: Long,
        val quantity: Long,
        val role: String,
        val settlementStatus: String,
        val chargedFee: JsonNode? = null,
    )

    private data class HttpFillPage(
        val fills: List<HttpOrderFill>,
        val settledFeeTotal: JsonNode?,
        val nextCursor: JsonNode,
    )

    private fun readOrderFills(
        http: HttpClient,
        url: String,
        orderId: String,
        query: String = "",
    ): HttpFillPage {
        val response = getOrderFills(http, url, orderId, query)
        assertEquals(200, response.statusCode(), response.body())
        val body = json.readTree(response.body())
        assertEquals(orderId, body.path("orderId").asString(), response.body())
        assertEquals("BTC-USDT", body.path("marketId").asString(), response.body())
        val fills = body.path("fills")
        assertTrue(fills.isArray, response.body())
        val entries =
            List(fills.size()) { index ->
                val fill = fills.path(index)
                val tradeId = fill.path("tradeId").asString()
                assertTrue(tradeId.isNotBlank(), response.body())
                HttpOrderFill(
                    tradeId = tradeId,
                    price = fill.path("price").longValue(),
                    quantity = fill.path("quantity").longValue(),
                    role = fill.path("role").asString(),
                    settlementStatus = fill.path("settlementStatus").asString(),
                    chargedFee = feeField(fill, "chargedFee"),
                )
            }
        return HttpFillPage(entries, feeField(body, "settledFeeTotal"), body.path("nextCursor"))
    }

    private fun feeField(
        body: JsonNode,
        name: String,
    ): JsonNode? {
        val fee = body.path(name)
        assertFalse(fee.isMissingNode, "응답에 $name 필드가 있어야 한다")
        return fee.takeUnless { it.isNull }
    }

    private fun usdtFee(amount: Long): JsonNode = json.readTree("""{"amount":"$amount","assetId":"USDT"}""")

    private fun getOrderFills(
        http: HttpClient,
        url: String,
        orderId: String,
        query: String = "",
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3/markets/BTC-USDT/orders/$orderId/fills$query"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun getLatestSettledTrade(
        http: HttpClient,
        url: String,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3/markets/BTC-USDT/trades/latest"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun assertCommittedChart(
        http: HttpClient,
        url: String,
        through: Long,
        volume: Long,
        closingPrice: Long? = null,
    ) {
        val request =
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3/markets/BTC-USDT/candles?interval=1m"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build()
        var chart = json.readTree("{}")
        await("정산 순번 $through 차트 조회", detail = { chart.toString() }) {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            chart = json.readTree(response.body())
            response.statusCode() == 200 &&
                chart.path("code").asString() == "CANDLES_FOUND" &&
                chart.path("asOfSettlementResultSequence").asLong(-1) == through
        }
        val candles = chart.path("candles")
        assertTrue(candles.isArray)
        assertEquals(volume, candles.sumOf { candle -> candle.path("volume").asString().toLong() })
        if (closingPrice == null) {
            assertTrue(candles.isEmpty)
        } else {
            assertEquals(100L, candles.first().path("open").longValue())
            assertEquals(closingPrice, candles.last().path("close").longValue())
        }
    }

    private fun verifyCancellationResponses(
        http: HttpClient,
        url: String,
        sellerOrderId: String,
        buyerOrderId: String,
    ) {
        fun cancel(
            user: String,
            orderId: String,
            sequence: Long,
        ) = post(
            http,
            url,
            "/markets/BTC-USDT/orders/$orderId/cancel",
            """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":1}""",
        )

        val first = cancel("seller", sellerOrderId, 2)
        assertEquals(202, first.statusCode(), first.body())
        val firstReceipt = json.readTree(first.body())
        assertEquals("ACCEPTED", firstReceipt.path("status").asString())
        assertEquals(sellerOrderId, firstReceipt.path("orderId").asString())
        assertEquals(TradingIdentifiers.cancel(lineage, 1), firstReceipt.path("cancelId").asString())

        val repeated = cancel("seller", sellerOrderId, 2)
        assertEquals(202, repeated.statusCode(), repeated.body())
        val repeatedReceipt = json.readTree(repeated.body())
        assertEquals("ACCEPTED", repeatedReceipt.path("status").asString())
        assertEquals(sellerOrderId, repeatedReceipt.path("orderId").asString())
        assertEquals(firstReceipt.path("cancelId").asString(), repeatedReceipt.path("cancelId").asString())

        val conflict = cancel("seller", buyerOrderId, 2)
        assertEquals(409, conflict.statusCode(), conflict.body())
        assertEquals("REQUEST_CONTENT_CONFLICT", json.readTree(conflict.body()).path("status").asString())

        val alreadyPending = cancel("seller", sellerOrderId, 3)
        assertEquals(422, alreadyPending.statusCode(), alreadyPending.body())
        assertEquals("CANCEL_PENDING", json.readTree(alreadyPending.body()).path("reason").asString())

        val wrongOwner = cancel("buyer", sellerOrderId, 2)
        assertEquals(422, wrongOwner.statusCode(), wrongOwner.body())
        assertEquals("NOT_ACTIVE", json.readTree(wrongOwner.body()).path("reason").asString())
    }

    @Test
    fun `WAS 정상 종료는 접수한 체결 정산과 취소 반환을 기다린다`() {
        verifyTradingDrain(TradingDrainOutcome.COMPLETED)
    }

    @Test
    fun `WAS 종료 대기가 만료돼도 미정산 체결과 취소는 엔진이 이어서 처리한다`() {
        verifyTradingDrain(TradingDrainOutcome.TIMED_OUT)
    }

    private fun verifyTradingDrain(expected: TradingDrainOutcome) {
        val shutdownProgress = CountDownLatch(1)
        val beforeWebServerShutdown = CallbackGate()
        withTradingNodes(
            consumerId = "query-test",
            persistSettlements = true,
            decorateFunds = { actual -> observeShutdownProgress(actual, shutdownProgress) },
        ) { harness ->
            val drainTimeoutMs = if (expected == TradingDrainOutcome.TIMED_OUT) 2_000 else 10_000
            val arguments = wasArguments(harness) + "--TRADING_GATEWAY_DRAIN_TIMEOUT_MS=$drainTimeoutMs"
            SpringApplicationBuilder(ExchangeCoreApplication::class.java).run(*arguments).use { was ->
                HttpClient.newHttpClient().use { http ->
                    val url = wasUrl(was)
                    val ordersPath = "/markets/BTC-USDT/orders"
                    for (user in listOf("buyer", "seller")) {
                        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())
                    }
                    val buy = post(http, url, ordersPath, orderBody("buyer", "BUY", 3))
                    assertEquals(202, buy.statusCode(), buy.body())
                    val buyId = OrderId(json.readTree(buy.body()).path("orderId").asString())
                    val restingSell = post(http, url, ordersPath, orderBody("seller", "SELL", 1, price = 101))
                    assertEquals(202, restingSell.statusCode(), restingSell.body())
                    val restingSellId = OrderId(json.readTree(restingSell.body()).path("orderId").asString())
                    await("미체결 주문 두 건이 자금에 반영됨") {
                        harness.fundsSnapshot
                            .get()
                            ?.results
                            ?.streams
                            ?.single()
                            ?.resultThrough == 2L
                    }

                    harness.settlementGate.paused.set(true)
                    try {
                        val crossingSell = post(http, url, ordersPath, orderBody("seller", "SELL", 1, sequence = 2))
                        assertEquals(202, crossingSell.statusCode(), crossingSell.body())
                        val cancel = postRecoveryCancel(http, url, buyId)
                        assertEquals(202, cancel.statusCode(), cancel.body())
                        assertEquals(TradingIdentifiers.cancel(lineage, 1), json.readTree(cancel.body()).path("cancelId").asString())
                        OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                            await("매칭이 체결과 취소를 모두 확정함") {
                                matching.request(OrderQuerySourceCommand.DescribeRecovery("query-test")).recovery?.resultThrough == 4L
                            }
                            val liveOrders = matching.request(OrderQuerySourceCommand.DescribeRecovery("query-test")).recovery?.orders
                            assertEquals(listOf(OrderQueryRecoveryOrder(restingSellId, UserId("seller"), Quantity(1))), liveOrders)
                        }
                        assertPendingTradingDrain(harness)

                        val gateway = was.getBean(BoundedAeronGateway::class.java)
                        if (expected == TradingDrainOutcome.COMPLETED) {
                            // 접수는 종료 이벤트에서 닫히고, HTTP 커넥터는 이벤트 전달이 끝난 뒤 정지한다.
                            was.addApplicationListener(
                                object : ApplicationListener<ContextClosedEvent> {
                                    override fun supportsAsyncExecution(): Boolean = false

                                    override fun onApplicationEvent(event: ContextClosedEvent) {
                                        if (event.applicationContext === was) beforeWebServerShutdown.pause()
                                    }
                                },
                            )
                        }
                        val contextClosed =
                            CompletableFuture.supplyAsync {
                                was.close()
                                checkNotNull(harness.fundsSnapshot.get())
                            }
                        assertTrue(shutdownProgress.await(10, TimeUnit.SECONDS), "Spring 종료가 자금에 진행 조회를 보내야 한다")
                        if (expected == TradingDrainOutcome.COMPLETED) {
                            assertTrue(beforeWebServerShutdown.reached.await(10, TimeUnit.SECONDS), "HTTP 서버 정지 직전이어야 한다")
                            val rejectedOrder = post(http, url, ordersPath, orderBody("buyer", "BUY", 1, sequence = 3))
                            assertShutdownRejected(rejectedOrder)
                            val rejectedCancel =
                                post(
                                    http,
                                    url,
                                    "$ordersPath/${restingSellId.value}/cancel",
                                    """{"userId":"seller","channel":0,"epoch":1,"sequence":3,"expectedConfigurationVersion":1}""",
                                )
                            assertShutdownRejected(rejectedCancel)
                        }
                        val outcome = gateway.beginShutdown()
                        assertSame(outcome, gateway.beginShutdown())
                        if (expected == TradingDrainOutcome.COMPLETED) {
                            assertFalse(outcome.isDone, "정산과 반환 전에는 완료로 판단할 수 없다")
                            beforeWebServerShutdown.release.countDown()
                            assertPendingTradingDrain(harness)
                            harness.settlementGate.pauseCancellations.set(true)
                            harness.settlementGate.paused.set(false)
                            await("체결 정산 뒤 취소 반환 대기") {
                                harness.fundsSnapshot
                                    .get()
                                    ?.results
                                    ?.streams
                                    ?.single()
                                    ?.resultThrough == 3L
                            }
                            assertFalse(outcome.isDone, "체결을 정산해도 취소 반환이 남아 있다")
                            assertFalse(contextClosed.isDone, "취소 반환이 끝나기 전 WAS가 닫힐 수 없다")
                            harness.settlementGate.pauseCancellations.set(false)
                        }
                        assertEquals(expected, outcome.get(10, TimeUnit.SECONDS))
                        val stateAtClose = contextClosed.get(10, TimeUnit.SECONDS)
                        assertFalse(was.isActive)
                        if (expected == TradingDrainOutcome.COMPLETED) {
                            assertEquals(4L, checkNotNull(stateAtClose.results).streams.single().resultThrough)
                        } else {
                            assertPendingTradingDrain(harness)
                        }
                    } finally {
                        beforeWebServerShutdown.release.countDown()
                        harness.settlementGate.paused.set(false)
                        harness.settlementGate.pauseCancellations.set(false)
                    }
                    await("체결 순번 3과 취소 순번 4가 자금에 반영됨") {
                        harness.fundsSnapshot
                            .get()
                            ?.results
                            ?.streams
                            ?.single()
                            ?.resultThrough == 4L
                    }
                    assertFinishedTradingDrain(checkNotNull(harness.fundsSnapshot.get()), restingSellId)
                }
            }
        }
    }

    private fun assertShutdownRejected(response: HttpResponse<String>) {
        assertEquals(503, response.statusCode(), response.body())
        assertEquals("NOT_SUBMITTED", json.readTree(response.body()).path("status").asString())
    }

    private fun assertPendingTradingDrain(harness: TradingHarness) {
        val snapshot = checkNotNull(harness.fundsSnapshot.get())
        val buyer = UserId("buyer")
        val quote = AssetId("USDT")
        val balance = snapshot.financial.balances.single { it.userId == buyer && it.assetId == quote }
        assertEquals(Balance(buyer, quote, Amount(700), Amount(300)), balance)
        assertEquals(
            4L,
            snapshot.dispatch.streams
                .single()
                .issued,
        )
        assertEquals(2L, checkNotNull(snapshot.results).streams.single().resultThrough)
    }

    private fun assertFinishedTradingDrain(
        snapshot: FundsRoleRecoveryState,
        restingSellId: OrderId,
    ) {
        val buyer = UserId("buyer")
        val seller = UserId("seller")
        val quote = AssetId("USDT")
        val base = AssetId("BTC")
        assertEquals(
            setOf(
                Balance(buyer, quote, Amount(900), Amount.ZERO),
                Balance(buyer, base, Amount(1), Amount.ZERO),
                Balance(seller, quote, Amount(100), Amount.ZERO),
                Balance(seller, base, Amount(1), Amount(1)),
            ),
            snapshot.financial.balances.toSet(),
        )
        val reservation =
            snapshot.financial.liveOrders
                .single()
                .reservation
        assertEquals(restingSellId, reservation.orderId)
        assertEquals(Price(101), reservation.limitPrice)
        assertEquals(Quantity(1), reservation.remainingQuantity)
        assertEquals(Amount(1), reservation.remainingAmount)
        assertTrue(snapshot.cancellations.isEmpty())
        val transactions = checkNotNull(snapshot.ledger).batches.flatMap { batch -> batch.transactions }
        val settlement = transactions.single { it.transactionType == LedgerTransactionType.SETTLEMENT }
        val release = transactions.single { it.transactionType == LedgerTransactionType.RELEASE }
        assertEquals(Amount(100), settlement.postings.single { it.accountId == "USER:buyer:USDT:HOLD" }.amount)
        assertEquals(Amount(200), release.postings.single { it.accountId == "USER:buyer:USDT:AVAILABLE" }.amount)
    }

    @Test
    fun `주문 응답 유실 뒤 새 WAS에서 같은 요청을 재전송하고 한 번 정산된 주문을 조회한다`() {
        val buyerToken = RequestToken(UserId("buyer"), channel = 0, epoch = 1, sequence = 1)
        val reservedBuyerBalance = Balance(buyerToken.userId, AssetId("USDT"), Amount(899), Amount(101))
        val lostReceipt = AtomicReference<AdmissionReceipt?>()
        withTradingNodes(
            consumerId = "query-test",
            feeRate = FeeRate(10_000),
            decorateFunds = { service -> dropFirstAdmissionReply(service, buyerToken, lostReceipt) },
        ) { harness ->
            val orderPath = "/markets/BTC-USDT/orders"
            val buyOrder = orderBody("buyer", "BUY", 1)
            val initialArguments =
                wasArguments(harness, queryEnabled = true) + "--TRADING_GATEWAY_RESULT_TIMEOUT_MS=1500"
            val initialPid =
                OrderRecoveryWas.start(initialArguments, directory.resolve("initial-was.log")).use { was ->
                    HttpClient.newHttpClient().use { http ->
                        awaitEmptyReady(harness, http, was.url)
                        val seller = submitSeller(http, was.url, quantity = 1)
                        val sellerOrderId = json.readTree(seller.body()).path("orderId").asString()
                        awaitQuery(harness, http, was.url, sellerOrderId, "RESTING", 0, 1, 0)
                        val epoch = post(http, was.url, "/channels/0/epoch", """{"userId":"buyer","expectedEpoch":0}""")
                        assertEquals(200, epoch.statusCode(), epoch.body())

                        harness.settlementGate.paused.set(true)
                        val unknown = post(http, was.url, orderPath, buyOrder)
                        assertEquals(504, unknown.statusCode(), unknown.body())
                        val unknownBody = json.readTree(unknown.body())
                        assertEquals("OUTCOME_UNKNOWN", unknownBody.path("status").asString())
                        assertEquals("RESULT_UNCONFIRMED", unknownBody.path("reason").asString())
                        assertEquals("buyer", unknownBody.path("userId").asString())
                        assertEquals(0, unknownBody.path("channel").asInt(-1))
                        assertEquals(1L, unknownBody.path("epoch").longValue())
                        assertEquals(1L, unknownBody.path("sequence").longValue())
                        assertTrue(unknownBody.path("orderId").isMissingNode || unknownBody.path("orderId").isNull)
                        val committed = checkNotNull(harness.fundsSnapshot.get()).financial
                        val buyerBalance = committed.balances.single { it.userId.value == "buyer" && it.assetId.value == "USDT" }
                        assertEquals(reservedBuyerBalance, buyerBalance)
                        val buyerInbox =
                            committed.inbox.channels.single { channel ->
                                channel.userId == buyerToken.userId && channel.channel == buyerToken.channel
                            }
                        assertEquals(lostReceipt.get(), buyerInbox.entries.single { it.sequence == buyerToken.sequence }.receipt)
                        assertEquals(2L, committed.lastAdmissionSequence)
                    }
                    was.pid
                }
            assertFalse(ProcessHandle.of(initialPid).isPresent, "첫 WAS가 종료돼야 한다")

            val original = checkNotNull(lostReceipt.get()) { "자금 엔진의 성공 응답이 유실돼야 한다" }
            val originalOrderId = checkNotNull(original.orderId).value
            // 새 클라이언트 세션이 이전 WAS의 Aeron 응답 채널을 재사용하지 않도록 분리한다.
            val restartedArguments = wasArguments(harness, queryEnabled = true, gatewayRoot = "gateway-restart")
            OrderRecoveryWas.start(restartedArguments, directory.resolve("restarted-was.log")).use { was ->
                assertTrue(was.pid != initialPid, "새 JVM에서 같은 요청을 다시 보내야 한다")
                HttpClient.newHttpClient().use { http ->
                    val recovered = post(http, was.url, orderPath, buyOrder)
                    assertEquals(202, recovered.statusCode(), recovered.body())
                    val recoveredBody = json.readTree(recovered.body())
                    val orderId = recoveredBody.path("orderId").asString()
                    val admissionSequence = recoveredBody.path("admissionSequence").longValue()
                    assertEquals("ACCEPTED", recoveredBody.path("status").asString())
                    assertEquals(originalOrderId, orderId)
                    assertEquals(original.admissionSequence, admissionSequence)
                    assertEquals(2L, admissionSequence)
                    assertEquals(original.marketAdmissionSequence, recoveredBody.path("marketAdmissionSequence").longValue())

                    val conflicting = post(http, was.url, orderPath, orderBody("buyer", "BUY", 1, price = 101))
                    assertEquals(409, conflicting.statusCode(), conflicting.body())
                    assertEquals("REQUEST_CONTENT_CONFLICT", json.readTree(conflicting.body()).path("status").asString())
                    awaitQuery(harness, http, was.url, orderId, "FILLED", 1, 0, 0, "PENDING", "SETTLEMENT", minimum = admissionSequence)
                    val beforeSettlement = checkNotNull(harness.fundsSnapshot.get())
                    val buyerBalance =
                        beforeSettlement.financial.balances.single { balance ->
                            balance.userId == buyerToken.userId && balance.assetId == reservedBuyerBalance.assetId
                        }
                    assertEquals(reservedBuyerBalance, buyerBalance)
                    assertEquals(2L, beforeSettlement.financial.lastAdmissionSequence)
                    val beforeSettlementStream = checkNotNull(beforeSettlement.results).streams.single()
                    assertEquals(1L, beforeSettlementStream.resultThrough)

                    harness.settlementGate.paused.set(false)
                    awaitQuery(harness, http, was.url, orderId, "FILLED", 1, 0, 0, minimum = admissionSequence)
                    val ack = post(http, was.url, "/channels/0/ack", """{"userId":"buyer","epoch":1,"through":1}""")
                    assertEquals(200, ack.statusCode(), ack.body())
                    assertEquals(1L, json.readTree(ack.body()).path("retiredThrough").longValue())
                    val retired = post(http, was.url, orderPath, buyOrder)
                    assertEquals(409, retired.statusCode(), retired.body())
                    assertEquals("RETIRED_UNAVAILABLE", json.readTree(retired.body()).path("status").asString())
                    val epoch = post(http, was.url, "/channels/0/epoch", """{"userId":"buyer","expectedEpoch":1}""")
                    assertEquals(200, epoch.statusCode(), epoch.body())
                    assertEquals(2L, json.readTree(epoch.body()).path("epoch").longValue())
                    val fenced = post(http, was.url, orderPath, buyOrder)
                    assertEquals(409, fenced.statusCode(), fenced.body())
                    assertEquals("FENCED_EPOCH", json.readTree(fenced.body()).path("status").asString())

                    val unaffordableOrder = orderBody("buyer", "BUY", 10, epoch = 2)
                    repeat(2) {
                        val rejected = post(http, was.url, orderPath, unaffordableOrder)
                        assertEquals(422, rejected.statusCode(), rejected.body())
                        val rejectedBody = json.readTree(rejected.body())
                        assertEquals("REJECTED", rejectedBody.path("status").asString())
                        assertEquals("INSUFFICIENT_BALANCE", rejectedBody.path("reason").asString())
                        val rejectedOrderId = rejectedBody.path("orderId")
                        assertTrue(rejectedOrderId.isMissingNode || rejectedOrderId.isNull)
                    }

                    val settled = getQuery(http, was.url, orderId, minimum = admissionSequence)
                    assertEquals(200, settled.statusCode(), settled.body())
                    val settledBody = json.readTree(settled.body())
                    assertEquals(orderId, settledBody.path("orderId").asString())
                    assertEquals("FILLED", settledBody.path("state").asString())
                    assertEquals("APPLIED", settledBody.path("financialStatus").asString())
                    assertEquals(1L, settledBody.path("filledQuantity").longValue())
                    assertEquals(2L, settledBody.path("coveredAdmissionSequence").longValue())
                    val finalFunds = checkNotNull(harness.fundsSnapshot.get())
                    assertFinalBalances(finalFunds, buyerQuote = 899, sellerQuote = 99)
                    assertEquals(mapOf(AssetId("USDT") to BigInteger.TWO), finalFunds.financial.feeRevenueByAsset)
                    assertEquals(2L, finalFunds.financial.lastAdmissionSequence)
                    val finalStream = checkNotNull(finalFunds.results).streams.single()
                    assertEquals(2L, finalStream.resultThrough)
                    assertTrue(finalFunds.financial.liveOrders.isEmpty())
                    assertEquals(4L, receiptCount(harness))
                }
            }
        }
    }

    @Test
    fun `전송 전에 막힌 요청을 그대로 다시 보내면 실제 자금 엔진이 한 번 접수한다`() {
        withTradingNodes(consumerId = "query-test") { harness ->
            val blockOffer = AtomicBoolean()
            val offerBlocked = AtomicBoolean()
            val settings =
                AeronGatewaySettings(
                    runRoot = directory.resolve("gateway"),
                    ingressEndpoints = harness.fundsSettings.fundsIngressEndpoints,
                    egressEndpoint = harness.nextGatewayEndpoint(),
                    resultTimeoutMs = 1_500,
                )
            val application = SpringApplicationBuilder(ExchangeCoreApplication::class.java)
            application.initializers({ context ->
                context.addBeanFactoryPostProcessor { factory ->
                    val gateway = factory.getBeanDefinition("boundedAeronGateway") as AbstractBeanDefinition
                    gateway.instanceSupplier =
                        Supplier {
                            BoundedAeronGateway(settings, commandEncoder = SplitFundsGatewayTransport.Companion::encodeCommand) { receive ->
                                val transport = SplitFundsGatewayTransport(settings, lineage, receive)
                                object : BoundedGatewayTransport by transport {
                                    override fun offer(bytes: ByteArray): Long {
                                        if (!blockOffer.get()) return transport.offer(bytes)
                                        offerBlocked.set(true)
                                        return Publication.BACK_PRESSURED
                                    }
                                }
                            }
                        }
                }
            })
            application.run(*wasArguments(harness, queryEnabled = true, egressEndpoint = settings.egressEndpoint)).use { context ->
                val url = wasUrl(context)
                val path = "/markets/BTC-USDT/orders"
                val request = orderBody("buyer", "BUY", 1)
                HttpClient.newHttpClient().use { http ->
                    awaitEmptyReady(harness, http, url)
                    val epoch = post(http, url, "/channels/0/epoch", """{"userId":"buyer","expectedEpoch":0}""")
                    assertEquals(200, epoch.statusCode(), epoch.body())
                    blockOffer.set(true)
                    val unsent = post(http, url, path, request)
                    assertEquals(503, unsent.statusCode(), unsent.body())
                    val unsentBody = json.readTree(unsent.body())
                    assertEquals("NOT_SUBMITTED", unsentBody.path("status").asString())
                    assertEquals("QUEUE_TIMEOUT", unsentBody.path("reason").asString())
                    assertEquals("buyer", unsentBody.path("userId").asString())
                    assertEquals(0, unsentBody.path("channel").asInt(-1))
                    assertEquals(1L, unsentBody.path("epoch").longValue())
                    assertEquals(1L, unsentBody.path("sequence").longValue())
                    val unsentOrderId = unsentBody.path("orderId")
                    assertTrue(unsentOrderId.isMissingNode || unsentOrderId.isNull)
                    assertTrue(offerBlocked.get())
                    val afterTimeout = checkNotNull(harness.fundsSnapshot.get()).financial
                    assertEquals(0L, afterTimeout.lastAdmissionSequence)
                    val buyerChannel = afterTimeout.inbox.channels.single()
                    assertTrue(buyerChannel.entries.isEmpty())
                    assertTrue(afterTimeout.liveOrders.isEmpty())
                    assertTrue(afterTimeout.balances.all { it.hold == Amount.ZERO })

                    blockOffer.set(false)
                    val accepted = post(http, url, path, request)
                    assertEquals(202, accepted.statusCode(), accepted.body())
                    val acceptedBody = json.readTree(accepted.body())
                    val orderId = acceptedBody.path("orderId").asString()
                    assertEquals(1L, acceptedBody.path("admissionSequence").longValue())
                    val duplicate = post(http, url, path, request)
                    assertEquals(202, duplicate.statusCode(), duplicate.body())
                    val duplicateBody = json.readTree(duplicate.body())
                    assertEquals(orderId, duplicateBody.path("orderId").asString())
                    assertEquals(1L, duplicateBody.path("admissionSequence").longValue())
                    awaitQuery(harness, http, url, orderId, "RESTING", 0, 1, 0)
                    val afterRetry = checkNotNull(harness.fundsSnapshot.get()).financial
                    val quote = afterRetry.balances.single { it.userId.value == "buyer" && it.assetId.value == "USDT" }
                    assertEquals(Balance(UserId("buyer"), AssetId("USDT"), Amount(900), Amount(100)), quote)
                    assertEquals(1L, afterRetry.lastAdmissionSequence)
                    assertEquals(1, afterRetry.liveOrders.size)
                }
            }
        }
    }

    @Test
    fun `자금 Archive 승인 위치에서 복원 잔고와 활성 예약을 대조한다`() {
        withTradingNodes(sourceRestart = true) { harness ->
            val buyer = UserId("buyer")
            val quote = AssetId("USDT")
            val market = MarketId("BTC-USDT")
            val epoch = harness.funds.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(buyer, 0, 0)))
            assertEquals("ISSUED", epoch.code)
            takeSnapshot(harness.fundsNode, harness.funds)

            val intent = OrderIntent(market, 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(3))
            val order = BoundedTradingCommand.Admit(RequestToken(buyer, 0, 1, 1), intent)
            val accepted = harness.funds.request(SplitOrderDeliveryCommand.Control(order))
            assertEquals("ACCEPTED", accepted.code)
            val receipt = checkNotNull(checkNotNull(accepted.control).admission)
            val orderId = checkNotNull(receipt.orderId)
            val admissionSequence = checkNotNull(receipt.admissionSequence)
            val approvalPosition = accepted.appliedLogPosition

            val settings = harness.fundsSettings
            val consensus = harness.fundsNode.consensusContext
            val archiveId = harness.fundsNode.archiveId
            val logChannel = ChannelUri.parse(consensus.logChannel())
            // Aeron은 UDP 로그 publication을 열 때 제어 포트를 wildcard로 바꾼다.
            logChannel.put("control", ChannelUri.replacePortWithWildcard(checkNotNull(logChannel.get("control"))))
            val archive =
                RecordedArchiveReader(
                    settings.transport,
                    consensus.logStreamId(),
                    logChannel.toString(),
                    expectedArchiveId = archiveId,
                )
            val read = archive.read(approvalPosition)
            val archived = assertIs<RecordedArchiveRead.Complete>(read, (read as? RecordedArchiveRead.Unavailable)?.reason)
            val successfulInputs = harness.openingInputs + AppliedFundsInput(order, accepted)
            val recorded = verifyArchivedFundsInputs(archived, archiveId, successfulInputs)
            val buyerOpening = recorded.filterIsInstance<BoundedTradingCommand.Funding>().single { it.command.opening.userId == buyer }
            val recordedBuy = recorded.filterIsInstance<BoundedTradingCommand.Admit>().single()
            val funded = buyerOpening.command.opening
            val reservationAmount =
                Amount(
                    Math.multiplyExact(requireNotNull(recordedBuy.intent.price).value, requireNotNull(recordedBuy.intent.quantity).value),
                )
            assertEquals(Amount(1_000), funded.amount)
            assertEquals(Amount(300), reservationAmount)

            // 원본이 없거나 읽은 위치가 다르면 다른 쪽의 잔고가 맞아도 대조할 수 없다.
            val buyerOpeningReply = harness.openingInputs.first().reply
            val openingPosition = buyerOpeningReply.appliedLogPosition
            for (missingPosition in listOf(openingPosition, approvalPosition)) {
                val incomplete = archived.copy(inputs = archived.inputs.filter { it.position != missingPosition })
                assertFailsWith<IllegalStateException> {
                    verifyArchivedFundsInputs(incomplete, archiveId, successfulInputs)
                }
            }
            assertFailsWith<IllegalStateException> {
                verifyArchivedFundsInputs(
                    archived.copy(consumedPosition = openingPosition),
                    archiveId,
                    successfulInputs,
                )
            }

            harness.funds.close()
            harness.fundsNode.close()
            harness.matchingNode.close()
            val restored = AtomicBoolean()
            val captured = AtomicReference<FundsAtLogPosition?>()
            val recovery = settings.copy(transport = settings.transport.copy(recoverExisting = true))
            DevelopmentSplitTradingNode
                .start(
                    recovery,
                    serviceDecorator = { adapter ->
                        observeFunds(adapter, restored, replayPosition = approvalPosition) { position, state ->
                            captured.compareAndSet(null, FundsAtLogPosition(position, state))
                        }
                    },
                ).use { node ->
                    await("자금 스냅샷과 Archive 주문의 같은 위치 복구") {
                        assertNull(node.error)
                        captured.get() != null
                    }
                    assertTrue(restored.get(), "실제 스냅샷 이미지가 필요하다")
                    val restoredFunds = checkNotNull(captured.get())
                    verifyRestoredFundsPosition(restoredFunds, accepted)
                    assertFailsWith<IllegalStateException> {
                        verifyRestoredFundsPosition(restoredFunds.copy(logPosition = approvalPosition + 32), accepted)
                    }
                    val differentLineage = accepted.lineage.copy(low = accepted.lineage.low + 1)
                    assertFailsWith<IllegalStateException> {
                        verifyRestoredFundsPosition(restoredFunds, accepted.copy(lineage = differentLineage))
                    }
                    val stateAtApproval = restoredFunds.state.financial
                    assertEquals(admissionSequence, stateAtApproval.lastAdmissionSequence)
                    val balance = stateAtApproval.balances.single { it.userId == buyer && it.assetId == quote }
                    val restoredOrder = stateAtApproval.liveOrders.single()
                    assertEquals(admissionSequence, restoredOrder.admissionSequence)
                    val reservation = restoredOrder.reservation
                    assertEquals(orderId, reservation.orderId)
                    assertEquals(buyer, reservation.userId)
                    assertEquals(quote, reservation.assetId)
                    assertEquals("ACTIVE", reservation.status.name)
                    assertEquals(reservationAmount, reservation.remainingAmount)
                    assertEquals(Balance(buyer, quote, Amount(700), Amount(300)), balance)

                    val preparation = checkNotNull(buyerOpeningReply.control?.funding)
                    assertEquals(preparation, stateAtApproval.preparations.single { it.opening.preparationId == funded.preparationId })
                    val comparisonScope = LedgerReconciliationScope(market, AssetId("BTC"), quote)
                    // 두 분개는 Archive에서 읽은 입력으로 이 시험 안에서 재구성한다.
                    val transactions =
                        listOf(
                            funded.transaction(preparation.ledgerTransactionId, preparation.occurredAt),
                            LedgerTransaction(
                                TradingIdentifiers.reserve(accepted.lineage, admissionSequence),
                                "RESERVE:${orderId.value}",
                                LedgerTransactionType.RESERVE,
                                Instant.ofEpochMilli(archived.inputs.single { it.position == approvalPosition }.timestamp),
                                listOf(
                                    LedgerPosting(funded.availableAccount, quote, LedgerPostingSide.DEBIT, reservationAmount),
                                    LedgerPosting(funded.holdAccount, quote, LedgerPostingSide.CREDIT, reservationAmount),
                                ),
                            ),
                        )
                    val activeHold = ReservationHold(market.value, orderId.value, buyer, quote, "ACTIVE", reservation.remainingAmount.value)
                    val reconciliation = LedgerReconciliation()
                    val comparison = LedgerReconciliationSnapshot(transactions, listOf(balance), listOf(activeHold))
                    val matched = reconciliation.compare(comparisonScope, comparison)
                    assertEquals(ReconciliationStatus.MATCHED, matched.status, matched.differences.toString())
                    val sameTotal = balance.copy(available = Amount(800), hold = Amount(200))
                    val wrongComparison = LedgerReconciliationSnapshot(transactions, listOf(sameTotal), listOf(activeHold))
                    val mismatched = reconciliation.compare(comparisonScope, wrongComparison)
                    assertEquals(ReconciliationStatus.MISMATCHED, mismatched.status)
                    assertEquals(
                        setOf(ReconciliationItem.AVAILABLE, ReconciliationItem.HOLD, ReconciliationItem.RESERVATION_HOLD),
                        mismatched.differences.map { it.item }.toSet(),
                    )
                }
        }
    }

    @Test
    fun `실제 Archive의 양쪽 snapshot 뒤 원본과 조회 ACK tail은 역할 재시작에 그대로 복원된다`() {
        withTradingNodes("query-test", sourceRestart = true) { harness ->
            for (user in listOf("seller", "buyer")) {
                assertEquals(
                    "ISSUED",
                    harness.funds.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(UserId(user), 0, 0))).code,
                )
            }

            fun admit(
                user: String,
                side: Side,
                quantity: Long,
            ) {
                val intent = OrderIntent(MarketId("BTC-USDT"), 1, side, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(quantity))
                assertEquals(
                    "ACCEPTED",
                    harness.funds
                        .request(
                            SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(UserId(user), 0, 1, 1), intent)),
                        ).code,
                )
            }

            admit("seller", Side.SELL, 3)
            await("첫 실제 결과의 자금 반영") {
                harness.funds.poll()
                harness.fundsSnapshot
                    .get()
                    ?.results
                    ?.streams
                    ?.single()
                    ?.resultThrough == 1L
            }
            assertEquals(
                0L,
                harness.fundsSnapshot
                    .get()
                    ?.queryAdmissions
                    ?.retiredThrough,
            )
            assertEquals(
                1,
                harness.fundsSnapshot
                    .get()
                    ?.queryAdmissions
                    ?.entries
                    ?.size,
            )
            OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { assertSourcePrefix(it, "BTC-USDT", 1, 0) }
            takeSnapshot(harness.fundsNode, harness.funds)
            takeSnapshot(harness.matchingNode, harness.funds)
            admit("buyer", Side.BUY, 1)
            await("snapshot 뒤 실제 결과의 자금 반영") {
                harness.funds.poll()
                harness.fundsSnapshot
                    .get()
                    ?.results
                    ?.streams
                    ?.single()
                    ?.resultThrough == 2L
            }
            val (expectedAdmission, expectedResult) =
                OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                    OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                        val admission = funds.request(OrderQuerySourceCommand.Read("query-test", null, 2))
                        val result = matching.request(OrderQuerySourceCommand.Read("query-test", "BTC-USDT", 2))
                        assertEquals("FACT", admission.code)
                        assertEquals("FACT", result.code)
                        // 신뢰하는 내부 소비자의 저장 확인을 실제 소스 복제 명령으로 확정한다.
                        assertEquals("ACKNOWLEDGED", funds.request(OrderQuerySourceCommand.Acknowledge("query-test", null, 1)).code)
                        assertEquals(
                            "ACKNOWLEDGED",
                            matching.request(OrderQuerySourceCommand.Acknowledge("query-test", "BTC-USDT", 1)).code,
                        )
                        admission to result
                    }
                }
            val expectedFinancial = checkNotNull(harness.fundsSnapshot.get()).financial
            harness.funds.close()
            harness.fundsNode.close()
            harness.matchingNode.close()
            assertTrue(harness.fundsNode.isClosed)
            assertTrue(harness.matchingNode.isClosed)
            val fundsRestored = AtomicBoolean()
            val matchingRestored = AtomicBoolean()
            val fundsRecovery = harness.fundsSettings.copy(transport = harness.fundsSettings.transport.copy(recoverExisting = true))
            val matchingRecovery =
                harness.matchingSettings.copy(transport = harness.matchingSettings.transport.copy(recoverExisting = true))
            val recoveredFunds =
                DevelopmentSplitTradingNode.start(
                    fundsRecovery,
                    serviceDecorator = { adapter ->
                        observeFunds(adapter, fundsRestored) { _, state -> harness.fundsSnapshot.set(state) }
                    },
                )
            recoveredFunds.use { fundsNode ->
                val recoveredMatching =
                    DevelopmentSplitTradingNode.start(
                        matchingRecovery,
                        serviceDecorator = { observeSnapshotRestore(it, matchingRestored) },
                    )
                recoveredMatching.use { matchingNode ->
                    await("실제 snapshot과 ACK tail의 역할 복원") { fundsNode.tradingReady && matchingNode.tradingReady }
                    assertTrue(fundsRestored.get(), "자금 역할은 실제 snapshot image를 읽어야 한다")
                    assertTrue(matchingRestored.get(), "매칭 역할은 실제 snapshot image를 읽어야 한다")
                    OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                        OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                            assertSourcePrefix(funds, null, 2, 1)
                            assertSourcePrefix(matching, "BTC-USDT", 2, 1)
                            assertEquals("PRUNED", funds.request(OrderQuerySourceCommand.Read("query-test", null, 1)).code)
                            assertEquals("PRUNED", matching.request(OrderQuerySourceCommand.Read("query-test", "BTC-USDT", 1)).code)
                            assertEquals(
                                expectedAdmission.admission,
                                funds.request(OrderQuerySourceCommand.Read("query-test", null, 2)).admission,
                            )
                            assertEquals(
                                expectedResult.result,
                                matching.request(OrderQuerySourceCommand.Read("query-test", "BTC-USDT", 2)).result,
                            )
                        }
                    }
                    val recovered = checkNotNull(harness.fundsSnapshot.get())
                    assertEquals(expectedFinancial.balances, recovered.financial.balances)
                    assertEquals(expectedFinancial.lastAdmissionSequence, recovered.financial.lastAdmissionSequence)
                    assertEquals(2L, checkNotNull(recovered.results).streams.single().resultThrough)
                    assertEquals(1L, checkNotNull(recovered.queryAdmissions).retiredThrough)
                    assertNull(fundsNode.error)
                    assertNull(matchingNode.error)
                    assertFalse(fundsNode.isClosed)
                    assertFalse(matchingNode.isClosed)
                }
                assertTrue(recoveredMatching.isClosed)
            }
            assertTrue(recoveredFunds.isClosed)
        }
    }

    @Test
    fun `같은 Archive와 PostgreSQL로 복구하면 지급부터 잔량 반환까지 대사한다`() {
        withTradingNodes("query-test", sourceRestart = true, persistSettlements = true) { harness ->
            val buyer = UserId("buyer")
            val seller = UserId("seller")
            val market = MarketId("BTC-USDT")
            for (user in listOf(buyer, seller)) {
                val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))
                assertEquals("ISSUED", harness.funds.request(rotate).code)
            }

            fun admit(
                user: UserId,
                side: Side,
                quantity: Long,
            ): AdmissionReceipt {
                val intent = OrderIntent(market, 1, side, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(quantity))
                val command = BoundedTradingCommand.Admit(RequestToken(user, 0, 1, 1), intent)
                val reply = harness.funds.request(SplitOrderDeliveryCommand.Control(command))
                assertEquals("ACCEPTED", reply.code)
                return checkNotNull(reply.control?.admission)
            }

            fun awaitSettlement(sequence: Long): FundsRoleRecoveryState {
                await("자금의 $sequence 번 매칭 결과 반영", { describeFunds(harness.fundsSnapshot.get()) }) {
                    harness.funds.poll()
                    val recovered = harness.fundsSnapshot.get()
                    val streams = recovered?.results?.streams
                    streams?.single()?.resultThrough == sequence
                }
                return checkNotNull(harness.fundsSnapshot.get())
            }

            val buy = admit(buyer, Side.BUY, 3)
            val buyOrderId = checkNotNull(buy.orderId)
            val reserved = awaitSettlement(1)
            val quote = AssetId("USDT")
            val reservedQuote = reserved.financial.balances.single { it.userId == buyer && it.assetId == quote }
            assertEquals(Balance(buyer, quote, Amount(700), Amount(300)), reservedQuote)

            // WAS 수집기가 시작되기 전의 미전달 분개를 스냅샷으로 남긴다.
            takeSnapshot(harness.fundsNode, harness.funds)
            takeSnapshot(harness.matchingNode, harness.funds)

            admit(seller, Side.SELL, 1)
            val partiallySettled = awaitSettlement(2)
            val buyerQuote = partiallySettled.financial.balances.single { it.userId == buyer && it.assetId == quote }
            assertEquals(Balance(buyer, quote, Amount(700), Amount(200)), buyerQuote)
            val restingOrder = partiallySettled.financial.liveOrders.single()
            assertEquals(Quantity(2), restingOrder.reservation.remainingQuantity)

            val cancel = SplitOrderDeliveryCommand.Cancel(RequestToken(buyer, 0, 1, 2), CancelIntent(market, buyOrderId, 1))
            assertEquals("ACCEPTED", harness.funds.request(cancel).code)
            val settled = awaitSettlement(3)
            assertFinalBalances(settled)
            assertTrue(settled.financial.liveOrders.isEmpty())

            val jdbc = harness.database.jdbc()

            fun readLedger() =
                jdbc.queryForList(
                    "select sequence, log_position, transactions::text as transactions " +
                        "from order_query.funds_ledger_batch order by sequence",
                )

            fun verifyReady(context: ConfigurableApplicationContext): Long {
                val ready = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY)
                assertNull(ready.reason)
                assertEquals(6L, ready.ledgerThrough)
                return checkNotNull(ready.logPosition)
            }

            fun verifyBlocked(
                gatewayRoot: String,
                reason: OrderQueryRecoveryFailure,
            ) {
                queryWas(harness, gatewayRoot = gatewayRoot).use { context ->
                    val blocked = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.BLOCKED)
                    assertEquals(reason, blocked.reason)
                }
            }

            val originalLedger =
                queryWas(harness, gatewayRoot = "recovery-before-restart").use { context ->
                    val verifiedPosition = verifyReady(context)
                    val persisted = readLedger()
                    assertEquals((1L..6L).toList(), persisted.map { it.getValue("sequence") })
                    val positions = persisted.map { it.getValue("log_position") as Long }
                    assertTrue(positions.zipWithNext().all { (before, after) -> before > 0L && before < after })
                    assertTrue(verifiedPosition >= positions.last())
                    val transactions = persisted.flatMap { row -> readRecoveryTransactions(row.getValue("transactions") as String) }
                    assertRecoveryLedgerTransactions(transactions)
                    OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { source ->
                        await("PostgreSQL 저장 뒤 원장 ACK 회수") {
                            source.request(OrderQuerySourceCommand.Describe).ledgerProgress?.retiredThrough == 6L
                        }
                    }
                    persisted
                }

            harness.funds.close()
            harness.fundsNode.close()
            harness.matchingNode.close()

            withRestartedTradingNodes(harness) {
                queryWas(harness, gatewayRoot = "recovery-query").use { context ->
                    verifyReady(context)
                    assertEquals(originalLedger, readLedger(), "재시작으로 커밋된 분개를 다시 쓰면 안 된다")
                }

                // 복구 응답의 판정 경계만 시험하면서 실제 Archive·DB와 총 자금은 유지한다.
                try {
                    harness.sourceReplies.rewriteRecovery.set { state ->
                        val balances =
                            state.balances.map { balance ->
                                if (balance.userId == buyer && balance.assetId == quote) {
                                    balance.copy(available = Amount(800), hold = Amount(100))
                                } else {
                                    balance
                                }
                            }
                        state.copy(balances = balances)
                    }
                    verifyBlocked("recovery-balance-mismatch", OrderQueryRecoveryFailure.BALANCE_MISMATCH)

                    harness.sourceReplies.rewriteRecovery.set { state ->
                        val orphan = OrderQueryRecoveryOrder(buyOrderId, buyer, Quantity(1), quote, Amount(100))
                        state.copy(orders = listOf(orphan))
                    }
                    verifyBlocked("recovery-orphan-order", OrderQueryRecoveryFailure.ORDERS_MISMATCH)
                } finally {
                    harness.sourceReplies.rewriteRecovery.set(null)
                }

                val restored = checkNotNull(harness.fundsSnapshot.get())
                assertFinalBalances(restored)
                assertTrue(restored.financial.liveOrders.isEmpty())
            }

            // 차변·대변은 서로 맞지만 실제 반환 200과 다른 199를 저장한다.
            val updateReleaseAmounts =
                """
                update order_query.funds_ledger_batch
                   set transactions = jsonb_set(
                       jsonb_set(transactions, '{0,postings,0,amount}', cast(? as jsonb)),
                       '{0,postings,1,amount}', cast(? as jsonb)
                   )
                 where sequence = 6
                """.trimIndent()
            assertEquals(1, jdbc.update(updateReleaseAmounts, "199", "199"))
            val corruptedLedger = readLedger()
            withRestartedTradingNodes(harness) {
                verifyBlocked("recovery-corrupt-query", OrderQueryRecoveryFailure.LEDGER_MISMATCH)
                assertEquals(corruptedLedger, readLedger(), "원장 대사는 손상된 분개를 자동 수정하면 안 된다")
                val restored = checkNotNull(harness.fundsSnapshot.get())
                assertFinalBalances(restored)
                assertTrue(restored.financial.liveOrders.isEmpty())

                assertEquals(1, jdbc.update(updateReleaseAmounts, "200.125", "200.125"))
                verifyBlocked("recovery-fractional-ledger", OrderQueryRecoveryFailure.LEDGER_MISMATCH)

                assertEquals(1, jdbc.update("update order_query.funds_ledger_batch set transactions = '[{}]'::jsonb where sequence = 6"))
                verifyBlocked("recovery-malformed-ledger", OrderQueryRecoveryFailure.LEDGER_MISMATCH)

                assertEquals(1, jdbc.update("delete from order_query.funds_ledger_batch where sequence = 6"))
                verifyBlocked("recovery-missing-ledger", OrderQueryRecoveryFailure.LEDGER_INCOMPLETE)

                // 실제 DB에서 원장 읽기가 실패해도 금액 불일치로 분류하면 안 된다.
                jdbc.execute("alter table order_query.funds_ledger_batch rename to temporarily_unreadable_ledger")
                try {
                    verifyBlocked("recovery-unreadable-ledger", OrderQueryRecoveryFailure.DB_UNAVAILABLE)
                } finally {
                    jdbc.execute("alter table order_query.temporarily_unreadable_ledger rename to funds_ledger_batch")
                }
            }
        }
    }

    @Test
    fun `원장 두 번째 저장에 실패하면 묶음을 롤백하고 커밋한 뒤 ACK한다`() {
        withTradingNodes("query-test", persistSettlements = true) { harness ->
            val jdbc = harness.database.jdbc()
            queryWas(harness, decorate = { store ->
                jdbc.execute(
                    """
                    create function order_query.reject_ledger_middle() returns trigger language plpgsql as '
                        begin
                            raise exception ''시험 원장 저장 충돌'' using errcode = ''40001'';
                        end;
                    '
                    """.trimIndent(),
                )
                jdbc.execute(
                    """
                    create trigger reject_ledger_middle before insert on order_query.funds_ledger_batch
                    for each row when (new.sequence = 2) execute function order_query.reject_ledger_middle()
                    """.trimIndent(),
                )
                store
            }).use { context ->
                try {
                    val blocked = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.BLOCKED)
                    assertEquals(OrderQueryRecoveryFailure.DB_UNAVAILABLE, blocked.reason)
                    assertTrue(storedLedgerRows(harness).isEmpty())
                    assertEquals(0L, harness.retiredLedgerThrough())
                    assertEquals(0, harness.sourceReplies.ledgerAcknowledgements.get())
                } finally {
                    jdbc.execute("drop trigger reject_ledger_middle on order_query.funds_ledger_batch")
                    jdbc.execute("drop function order_query.reject_ledger_middle()")
                }

                assertEquals(2L, awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY).ledgerThrough)
                assertEquals(listOf(1L, 2L), storedLedgerRows(harness).map { it.getValue("sequence") })
                assertEquals(2L, harness.retiredLedgerThrough())
                assertEquals(1, harness.sourceReplies.ledgerAcknowledgements.get())
            }
        }
    }

    @Test
    fun `원장 커밋 응답을 잃으면 저장된 묶음을 다시 대조한 뒤 한 번만 ACK한다`() {
        withTradingNodes("query-test", persistSettlements = true) { harness ->
            val firstCommit = CountDownLatch(1)
            val storedPages = AtomicInteger()
            val sequences = listOf(1L, 2L)
            val replies = harness.sourceReplies

            try {
                queryWas(harness, decorate = { store ->
                    object : OrderQueryFeedStore by store {
                        override fun applyLedgerPage(batches: List<FundsLedgerBatch>): Long {
                            assertEquals(sequences, batches.map { it.sequence })
                            val through = store.applyLedgerPage(batches)
                            if (storedPages.incrementAndGet() == 1) {
                                replies.pauseDescriptions.set(true)
                                firstCommit.countDown()
                                throw IllegalStateException("시험에서 커밋 완료 응답을 유실한다")
                            }
                            return through
                        }
                    }
                }).use { context ->
                    assertTrue(firstCommit.await(10, TimeUnit.SECONDS), "두 지급 분개가 ACK 전에 커밋되어야 한다")
                    val savedRows = storedLedgerRows(harness)
                    assertEquals(sequences, savedRows.map { it.getValue("sequence") })
                    assertEquals(0L, harness.retiredLedgerThrough())
                    assertEquals(0, replies.ledgerAcknowledgements.get())

                    replies.pauseDescriptions.set(false)
                    assertEquals(2L, awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY).ledgerThrough)
                    assertEquals(2, storedPages.get())
                    assertEquals(2L, harness.retiredLedgerThrough())
                    assertEquals(1, replies.ledgerAcknowledgements.get())
                    assertEquals(savedRows, storedLedgerRows(harness))
                }
            } finally {
                replies.pauseDescriptions.set(false)
            }
        }
    }

    @Test
    fun `원장 ACK 응답을 잃으면 회수 순번을 읽고 다음 분개를 처리한다`() {
        withTradingNodes("query-test", persistSettlements = true) { harness ->
            val replies = harness.sourceReplies
            replies.dropNextLedgerAcknowledgement.set(true)

            try {
                queryWas(harness).use { context ->
                    assertTrue(replies.dropped.await(10, TimeUnit.SECONDS), "원장 회수 뒤 ACK 응답이 유실되어야 한다")
                    val savedRows = storedLedgerRows(harness)
                    assertEquals(listOf(1L, 2L), savedRows.map { it.getValue("sequence") })
                    assertEquals(2L, harness.retiredLedgerThrough())
                    assertEquals(1, replies.ledgerAcknowledgements.get())

                    replies.pauseDescriptions.set(false)
                    assertEquals(2L, awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY).ledgerThrough)
                    val opening = OpeningBalance("opening-late", UserId("late"), AssetId("USDT"), Amount(1))
                    val payload = DevelopmentBalanceCommandPayload(opening, "ledger-opening-late", Instant.EPOCH)
                    val command = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))
                    assertEquals("PREPARED", harness.funds.request(command).code)
                    await("후속 원장 3번 회수") { harness.retiredLedgerThrough() == 3L }

                    val updatedRows = storedLedgerRows(harness)
                    assertEquals(listOf(1L, 2L, 3L), updatedRows.map { it.getValue("sequence") })
                    assertEquals(savedRows, updatedRows.take(2))
                    assertEquals(2, replies.ledgerAcknowledgements.get())
                }
            } finally {
                replies.pauseDescriptions.set(false)
            }
        }
    }

    private fun TradingHarness.retiredLedgerThrough(): Long? {
        val snapshot = fundsSnapshot.get()
        return snapshot?.ledger?.retiredThrough
    }

    private fun storedLedgerRows(harness: TradingHarness): List<Map<String, Any?>> = storedLedgerRows(harness.database.jdbc())

    private fun storedLedgerRows(jdbc: JdbcTemplate): List<Map<String, Any?>> =
        jdbc.queryForList(
            "select sequence, log_position, transactions::text from order_query.funds_ledger_batch order by sequence",
        )

    @Test
    fun `한 Aeron 정산 묶음의 두 체결은 재전송과 재시작 뒤에도 원장에 한 번씩 남는다`() {
        withTradingNodes("query-test", sourceRestart = true, persistSettlements = true) { harness ->
            val market = MarketId("BTC-USDT")
            val buyer = UserId("buyer")
            val seller = UserId("seller")
            for (user in listOf(buyer, seller)) {
                val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))
                assertEquals("ISSUED", harness.funds.request(rotate).code)
            }

            fun admit(
                user: UserId,
                side: Side,
                quantity: Long,
                sequence: Long,
            ) {
                val intent = OrderIntent(market, 1, side, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(quantity))
                val command = BoundedTradingCommand.Admit(RequestToken(user, 0, 1, sequence), intent)
                assertEquals("ACCEPTED", harness.funds.request(SplitOrderDeliveryCommand.Control(command)).code)
            }

            admit(seller, Side.SELL, 3, 1)
            await("매도 대기 결과의 자금 적용") {
                harness.funds.poll()
                val streams =
                    harness.fundsSnapshot
                        .get()
                        ?.results
                        ?.streams
                streams?.single()?.resultThrough == 1L
            }
            harness.settlementGate.paused.set(true)
            admit(buyer, Side.BUY, 1, 1)
            admit(buyer, Side.BUY, 1, 2)

            val results =
                OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                    await("두 매수 체결의 매칭 로그 반영") {
                        harness.funds.poll()
                        matching.request(OrderQuerySourceCommand.DescribeRecovery("query-test")).recovery?.resultThrough == 3L
                    }
                    (2L..3L).map { sequence ->
                        checkNotNull(matching.request(OrderQuerySourceCommand.Read("query-test", market.value, sequence)).result)
                    }
                }
            val pending =
                harness.fundsSnapshot
                    .get()
                    ?.results
                    ?.streams
            assertEquals(1L, pending?.single()?.resultThrough)
            takeSnapshot(harness.fundsNode, harness.funds)
            takeSnapshot(harness.matchingNode, harness.funds)

            val command = SplitResultDeliveryCommand.ApplyBatch(results)
            val applied =
                DevelopmentSplitResultDeliveryClient(harness.fundsEndpoint, 10_000).use { funds ->
                    val reply = funds.request(command)
                    assertEquals("APPLIED", reply.code)
                    assertEquals(3L, reply.ack?.through)
                    val repeated = funds.request(command)
                    assertEquals("DUPLICATE", repeated.code)
                    assertEquals(reply.ack, repeated.ack)
                    reply
                }
            DevelopmentSplitResultDeliveryClient(harness.matchingEndpoint, 10_000).use { matching ->
                assertEquals("ACKNOWLEDGED", matching.request(SplitResultDeliveryCommand.RecordAck(checkNotNull(applied.ack))).code)
            }
            val beforeRestart = checkNotNull(harness.fundsSnapshot.get())
            val expectedBalance = Balance(buyer, AssetId("USDT"), Amount(800), Amount.ZERO)
            assertTrue(expectedBalance in beforeRestart.financial.balances)

            harness.funds.close()
            harness.fundsNode.close()
            harness.matchingNode.close()
            withRestartedTradingNodes(harness) {
                assertEquals(beforeRestart.financial.balances, checkNotNull(harness.fundsSnapshot.get()).financial.balances)
                queryWas(harness, gatewayRoot = "batch-ledger", requireRecoveryReady = true).use { context ->
                    assertEquals(7L, awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY).ledgerThrough)
                    val rows = storedLedgerRows(harness)
                    assertEquals((1L..7L).toList(), rows.map { it.getValue("sequence") })
                    val settlements = rows.takeLast(2)
                    val positions = settlements.map { it.getValue("log_position") }
                    assertEquals(listOf(applied.appliedLogPosition, applied.appliedLogPosition), positions)
                    val transactions = settlements.flatMap { readRecoveryTransactions(it.getValue("transactions") as String) }
                    val types = transactions.map { it.transactionType }
                    assertEquals(listOf(LedgerTransactionType.SETTLEMENT, LedgerTransactionType.SETTLEMENT), types)
                    assertEquals(2, transactions.map { it.ledgerTransactionId }.toSet().size)
                }
            }
        }
    }

    @Test
    fun `원장 ACK 전에 DB 첫 기록을 잃으면 마지막 순번이 남아 있어도 회수하지 않는다`() {
        withTradingNodes("query-test", persistSettlements = true) { harness ->
            val gate = CallbackGate()
            val jdbc = harness.database.jdbc()
            val firstEgress: String

            fun storedSequences() =
                jdbc.queryForList("select sequence from order_query.funds_ledger_batch order by sequence", Long::class.java)

            try {
                queryWas(harness, gatewayRoot = "ledger-ack-lost", decorate = { store ->
                    object : OrderQueryFeedStore by store {
                        override fun applyLedgerPage(batches: List<FundsLedgerBatch>): Long {
                            val committed = store.applyLedgerPage(batches)
                            if (committed == 2L) gate.pause()
                            return committed
                        }
                    }
                }).use { context ->
                    firstEgress = context.environment.getRequiredProperty("TRADING_GATEWAY_EGRESS_ENDPOINT")
                    assertTrue(gate.reached.await(10, TimeUnit.SECONDS), "두 지급 기록이 커밋된 뒤 ACK 전에서 멈춰야 한다")
                    assertEquals(listOf(1L, 2L), storedSequences())
                    OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                        val progress = checkNotNull(funds.request(OrderQuerySourceCommand.Describe).ledgerProgress)
                        assertEquals(2L, progress.issued)
                        assertEquals(0L, progress.retiredThrough)
                    }
                }
            } finally {
                gate.release.countDown()
            }

            assertEquals(1, jdbc.update("delete from order_query.funds_ledger_batch where sequence = 1"))
            assertEquals(listOf(2L), storedSequences())
            queryWas(harness, gatewayRoot = "ledger-ack-gap").use { context ->
                assertNotEquals(firstEgress, context.environment.getRequiredProperty("TRADING_GATEWAY_EGRESS_ENDPOINT"))
                val blocked = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.BLOCKED)
                assertEquals(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, blocked.reason)
                assertEquals(listOf(2L), storedSequences())
                OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                    val progress = checkNotNull(funds.request(OrderQuerySourceCommand.Describe).ledgerProgress)
                    assertEquals(0L, progress.retiredThrough)
                    val original = funds.request(OrderQuerySourceCommand.ReadLedger("query-test", 1))
                    assertEquals("FACT", original.code)
                    assertEquals(1L, original.ledgerBatch?.sequence)
                }
            }
        }
    }

    @Test
    fun `회수된 원장의 중간 기록이 없으면 새로 저장할 분개도 회수하지 않는다`() {
        withTradingNodes("query-test", persistSettlements = true) { harness ->
            queryWas(harness, gatewayRoot = "retired-ledger-prefix").use { context ->
                val ready = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY)
                assertEquals(2L, ready.ledgerThrough)
                OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                    await("첫 두 지급의 원장 회수") {
                        funds.request(OrderQuerySourceCommand.Describe).ledgerProgress?.retiredThrough == 2L
                    }
                }
            }

            val opening = OpeningBalance("opening-late", UserId("late"), AssetId("USDT"), Amount(1))
            val payload = DevelopmentBalanceCommandPayload(opening, "ledger-opening-late", Instant.EPOCH)
            val command = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))
            SplitOrderDeliveryClient(harness.fundsEndpoint, 10_000).use { writer ->
                assertEquals("PREPARED", writer.request(command).code)
            }
            val jdbc = harness.database.jdbc()
            assertEquals(1, jdbc.update("delete from order_query.funds_ledger_batch where sequence = 1"))

            queryWas(harness, gatewayRoot = "retired-ledger-gap").use { context ->
                val blocked = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.BLOCKED)
                assertEquals(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, blocked.reason)
                val persisted =
                    jdbc.queryForList("select sequence from order_query.funds_ledger_batch order by sequence", Long::class.java)
                assertEquals(listOf(2L), persisted)
                OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                    val progress = checkNotNull(funds.request(OrderQuerySourceCommand.Describe).ledgerProgress)
                    assertEquals(3L, progress.issued)
                    assertEquals(2L, progress.retiredThrough)
                    val retained = funds.request(OrderQuerySourceCommand.ReadLedger("query-test", 3))
                    assertEquals("FACT", retained.code)
                    assertEquals(3L, retained.ledgerBatch?.sequence)
                }
            }
        }
    }

    @Test
    fun `복구 중 HTTP 주문과 취소를 막고 대사 완료 뒤 같은 토큰으로 한 번씩 접수한다`() {
        withTradingNodes("query-test", sourceRestart = true, persistSettlements = true) { harness ->
            val buyer = UserId("buyer")
            val quote = AssetId("USDT")
            for (user in listOf(buyer, UserId("seller"))) {
                val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))
                assertEquals("ISSUED", harness.funds.request(rotate).code)
            }
            takeSnapshot(harness.fundsNode, harness.funds)
            takeSnapshot(harness.matchingNode, harness.funds)

            harness.settlementGate.paused.set(true)
            val intent = OrderIntent(MarketId("BTC-USDT"), 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(3))
            val command = BoundedTradingCommand.Admit(RequestToken(buyer, 0, 1, 1), intent)
            val accepted = harness.funds.request(SplitOrderDeliveryCommand.Control(command))
            assertEquals("ACCEPTED", accepted.code)
            val orderId = checkNotNull(accepted.control?.admission?.orderId)
            OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                await("매칭은 결과를 확정했지만 자금에는 아직 미전달") {
                    harness.funds.poll()
                    val state = matching.request(OrderQuerySourceCommand.DescribeRecovery("query-test"))
                    state.recovery?.resultThrough == 1L
                }
            }
            val beforeRestart = checkNotNull(harness.fundsSnapshot.get())
            assertEquals(0L, checkNotNull(beforeRestart.results).streams.single().resultThrough)

            harness.funds.close()
            harness.fundsNode.close()
            harness.matchingNode.close()

            withRestartedTradingNodes(harness, expectedResultThrough = 0) {
                queryWas(harness, gatewayRoot = "recovery-pending-result", requireRecoveryReady = true).use { context ->
                    val worker = context.getBean(OrderQueryFeedWorker::class.java)
                    val jdbc = harness.database.jdbc()
                    await("원장 저장과 미완료 결과의 재개 판정 요청") {
                        val stored = jdbc.queryForObject("select count(*) from order_query.funds_ledger_batch", Long::class.java)
                        stored == 3L && harness.sourceReplies.recoveryDescriptions.get() >= 2
                    }
                    assertEquals(OrderQueryRecoveryStatus.RECOVERING, worker.recoveryVerdict.status)
                    val pending = checkNotNull(harness.fundsSnapshot.get())
                    assertEquals(0L, checkNotNull(pending.results).streams.single().resultThrough)

                    val url = wasUrl(context)
                    HttpClient.newHttpClient().use { http ->
                        assertRecoveryRequestsBlocked(harness, http, url, orderId, "RECOVERY_IN_PROGRESS")

                        harness.settlementGate.paused.set(false)
                        val ready = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY)
                        assertEquals(3L, ready.ledgerThrough)
                        val recovered = checkNotNull(harness.fundsSnapshot.get())
                        assertEquals(1L, checkNotNull(recovered.results).streams.single().resultThrough)
                        val balance = recovered.financial.balances.single { it.userId == buyer && it.assetId == quote }
                        assertEquals(Balance(buyer, quote, Amount(700), Amount(300)), balance)
                        val recoveredOrder = recovered.financial.liveOrders.single()
                        val reservation = recoveredOrder.reservation
                        assertEquals(orderId, reservation.orderId)
                        assertEquals(Amount(300), reservation.remainingAmount)
                        assertEquals(Quantity(3), reservation.remainingQuantity)

                        val sell = postRecoverySell(http, url)
                        assertEquals(202, sell.statusCode(), sell.body())
                        val sellId = OrderId(json.readTree(sell.body()).path("orderId").asString())
                        val cancel = postRecoveryCancel(http, url, orderId)
                        assertEquals(202, cancel.statusCode(), cancel.body())
                        val cancelId = json.readTree(cancel.body()).path("cancelId").asString()
                        assertEquals(TradingIdentifiers.cancel(lineage, 1), cancelId)

                        val repeatedSell = postRecoverySell(http, url)
                        assertEquals(202, repeatedSell.statusCode(), repeatedSell.body())
                        assertEquals(sellId.value, json.readTree(repeatedSell.body()).path("orderId").asString())
                        val repeatedCancel = postRecoveryCancel(http, url, orderId)
                        assertEquals(202, repeatedCancel.statusCode(), repeatedCancel.body())
                        assertEquals(cancelId, json.readTree(repeatedCancel.body()).path("cancelId").asString())

                        await("매수 예약 반환과 매도 신규 예약 분개 저장") {
                            val results = harness.fundsSnapshot.get()?.results
                            val resultThrough = results?.streams?.single()?.resultThrough
                            val count = jdbc.queryForObject("select count(*) from order_query.funds_ledger_batch", Long::class.java)
                            resultThrough == 3L && count == 5L
                        }
                        val settled = checkNotNull(harness.fundsSnapshot.get())
                        val balances = settled.financial.balances.associateBy { it.userId to it.assetId }
                        val seller = UserId("seller")
                        val btc = AssetId("BTC")
                        assertEquals(Balance(buyer, quote, Amount(1_000), Amount(0)), balances[buyer to quote])
                        assertEquals(Balance(seller, btc, Amount(2), Amount(1)), balances[seller to btc])
                        assertEquals(2L, settled.financial.lastAdmissionSequence)
                        assertEquals(1L, settled.lastCancellationSequence)
                        val dispatch = settled.dispatch.streams.single()
                        val liveOrder = settled.financial.liveOrders.single()
                        assertEquals(3L, dispatch.issued)
                        assertEquals(sellId, liveOrder.reservation.orderId)
                        OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
                            val description = matching.request(OrderQuerySourceCommand.DescribeRecovery("query-test"))
                            val recoveredBook = checkNotNull(description.recovery)
                            assertEquals(listOf(OrderQueryRecoveryOrder(sellId, seller, Quantity(1))), recoveredBook.orders)
                        }
                        val transactions =
                            jdbc
                                .queryForList(
                                    "select transactions::text from order_query.funds_ledger_batch order by sequence",
                                    String::class.java,
                                ).flatMap { readRecoveryTransactions(checkNotNull(it)) }
                        assertEquals(
                            listOf(
                                LedgerTransactionType.OPENING,
                                LedgerTransactionType.OPENING,
                                LedgerTransactionType.RESERVE,
                                LedgerTransactionType.RESERVE,
                                LedgerTransactionType.RELEASE,
                            ),
                            transactions.map { it.transactionType },
                        )
                        assertEquals(listOf(Amount(1), Amount(1)), transactions[3].postings.map { it.amount })
                        assertEquals(listOf(Amount(300), Amount(300)), transactions[4].postings.map { it.amount })
                    }
                }
            }
        }
    }

    @Test
    fun `원장 불일치면 재시작 뒤에도 HTTP 주문과 취소가 자금에 적용되지 않는다`() {
        withTradingNodes("query-test", sourceRestart = true, persistSettlements = true) { harness ->
            val seller = UserId("seller")
            val buyer = UserId("buyer")
            for (user in listOf(buyer, seller)) {
                val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))
                assertEquals("ISSUED", harness.funds.request(rotate).code)
            }
            val intent = OrderIntent(MarketId("BTC-USDT"), 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(3))
            val command = BoundedTradingCommand.Admit(RequestToken(buyer, 0, 1, 1), intent)
            val accepted = harness.funds.request(SplitOrderDeliveryCommand.Control(command))
            assertEquals("ACCEPTED", accepted.code)
            val orderId = checkNotNull(accepted.control?.admission?.orderId)

            queryWas(harness, gatewayRoot = "recovery-before-corruption", requireRecoveryReady = true).use { context ->
                val ready = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY)
                assertEquals(3L, ready.ledgerThrough)
                OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
                    await("원장 3번 저장 뒤 ACK 확정") {
                        funds.request(OrderQuerySourceCommand.Describe).ledgerProgress?.retiredThrough == 3L
                    }
                }
                takeSnapshot(harness.fundsNode, harness.funds)
                takeSnapshot(harness.matchingNode, harness.funds)
            }

            val jdbc = harness.database.jdbc()
            // 균형은 맞지만 자금 엔진에 기록된 예약 300과 다른 금액을 저장한다.
            val updateReserveAmounts =
                """
                update order_query.funds_ledger_batch
                   set transactions = jsonb_set(
                       jsonb_set(transactions, '{0,postings,0,amount}', '299'::jsonb),
                       '{0,postings,1,amount}', '299'::jsonb
                   )
                 where sequence = 3
                """.trimIndent()
            assertEquals(1, jdbc.update(updateReserveAmounts))
            val readLedger = "select sequence, log_position, transactions::text from order_query.funds_ledger_batch order by sequence"
            val corruptedLedger = jdbc.queryForList(readLedger)
            assertEquals(3, corruptedLedger.size)

            harness.funds.close()
            harness.fundsNode.close()
            harness.matchingNode.close()
            withRestartedTradingNodes(harness, expectedResultThrough = 1) {
                repeat(2) { restart ->
                    queryWas(harness, gatewayRoot = "recovery-blocked-$restart", requireRecoveryReady = true).use { context ->
                        val blocked = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.BLOCKED)
                        assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, blocked.reason)
                        HttpClient.newHttpClient().use { http ->
                            assertRecoveryRequestsBlocked(harness, http, wasUrl(context), orderId, "RECOVERY_BLOCKED")
                        }
                        assertEquals(corruptedLedger, jdbc.queryForList(readLedger))
                    }
                }
            }
        }
    }

    @Test
    fun `빈 생성을 지연해도 실시간 복구 대사가 끝나면 HTTP 주문을 받는다`() {
        withTradingNodes("query-test", persistSettlements = true) { harness ->
            val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(UserId("seller"), 0, 0))
            assertEquals("ISSUED", harness.funds.request(rotate).code)
            val arguments = wasArguments(harness, queryEnabled = true, requireRecoveryReady = true)
            SpringApplicationBuilder(ExchangeCoreApplication::class.java)
                .run(*arguments, "--spring.main.lazy-initialization=true")
                .use { context ->
                    HttpClient.newHttpClient().use { http ->
                        val url = wasUrl(context)
                        var response = postRecoverySell(http, url)
                        await("실시간 대사 뒤 주문 접수", { response.body() }) {
                            if (response.statusCode() == 503) {
                                assertEquals("RECOVERY_IN_PROGRESS", json.readTree(response.body()).path("reason").asString())
                                response = postRecoverySell(http, url)
                            }
                            response.statusCode() != 503
                        }
                        assertEquals(202, response.statusCode(), response.body())
                        assertEquals(1L, json.readTree(response.body()).path("admissionSequence").longValue())
                    }
                }
        }
    }

    @Test
    fun `복구 보호에는 수집기가 필요하고 원본이 복구를 지원하지 않으면 HTTP 주문을 막는다`() {
        withTradingNodes("query-test") { harness ->
            val failure =
                assertFailsWith<BeanCreationException> {
                    val arguments = wasArguments(harness, gatewayRoot = "recovery-no-consumer", requireRecoveryReady = true)
                    SpringApplicationBuilder(ExchangeCoreApplication::class.java).run(*arguments).use {}
                }
            assertTrue(
                generateSequence<Throwable>(failure) { it.cause }.any { it.message?.contains("exchange.order-query.consumer-id") == true },
                failure.message,
            )

            val seller = UserId("seller")
            val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(seller, 0, 0))
            assertEquals("ISSUED", harness.funds.request(rotate).code)
            queryWas(harness, gatewayRoot = "recovery-scope-unsupported", requireRecoveryReady = true).use { context ->
                val blocked = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.BLOCKED)
                assertEquals(OrderQueryRecoveryFailure.SCOPE_UNSUPPORTED, blocked.reason)
                HttpClient.newHttpClient().use { http ->
                    val response = postRecoverySell(http, wasUrl(context))
                    assertEquals(503, response.statusCode(), response.body())
                    val body = json.readTree(response.body())
                    assertEquals("NOT_SUBMITTED", body.path("status").asString(), response.body())
                    assertEquals("RECOVERY_BLOCKED", body.path("reason").asString(), response.body())
                }
                val saved = checkNotNull(harness.fundsSnapshot.get())
                assertEquals(0L, saved.financial.lastAdmissionSequence)
                assertTrue(saved.financial.liveOrders.isEmpty())
            }
        }
    }

    private fun assertRecoveryRequestsBlocked(
        harness: TradingHarness,
        http: HttpClient,
        url: String,
        orderId: OrderId,
        reason: String,
    ) {
        val responses = listOf(postRecoverySell(http, url), postRecoveryCancel(http, url, orderId))
        for ((index, response) in responses.withIndex()) {
            assertEquals(503, response.statusCode(), response.body())
            val body = json.readTree(response.body())
            assertEquals("NOT_SUBMITTED", body.path("status").asString(), response.body())
            assertEquals(reason, body.path("reason").asString(), response.body())
            assertEquals(1L, body.path("epoch").longValue(), response.body())
            assertEquals(0, body.path("channel").intValue(), response.body())
            assertEquals(if (index == 0) 1L else 2L, body.path("sequence").longValue(), response.body())
            val resultId = body.path(if (index == 0) "orderId" else "cancelId")
            assertTrue(resultId.isMissingNode || resultId.isNull, response.body())
        }
        OrderQuerySourceClient(harness.fundsEndpoint, 10_000).use { funds ->
            val progress = checkNotNull(funds.request(OrderQuerySourceCommand.Describe).ledgerProgress)
            assertEquals(3L, progress.issued)
        }
        val saved = checkNotNull(harness.fundsSnapshot.get())
        val buyer = UserId("buyer")
        val seller = UserId("seller")
        val quote = AssetId("USDT")
        val btc = AssetId("BTC")
        val balances = saved.financial.balances.associateBy { it.userId to it.assetId }
        assertEquals(Balance(buyer, quote, Amount(700), Amount(300)), balances[buyer to quote])
        assertEquals(Balance(seller, btc, Amount(3), Amount(0)), balances[seller to btc])
        assertEquals(1L, saved.financial.lastAdmissionSequence)
        assertEquals(0L, saved.lastCancellationSequence)
        val dispatch = saved.dispatch.streams.single()
        val liveOrder = saved.financial.liveOrders.single()
        assertEquals(1L, dispatch.issued)
        assertEquals(orderId, liveOrder.reservation.orderId)
        val inbox = saved.financial.inbox
        val channels = inbox.channels.associateBy { it.userId }
        assertEquals(0L, channels.getValue(seller).processedThrough)
        assertEquals(1L, channels.getValue(buyer).processedThrough)
        assertTrue(channels.getValue(buyer).cancelEntries.isEmpty())
        OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { matching ->
            val restoredBook = checkNotNull(matching.request(OrderQuerySourceCommand.DescribeRecovery("query-test")).recovery)
            assertEquals(listOf(OrderQueryRecoveryOrder(orderId, buyer, Quantity(3))), restoredBook.orders)
        }
    }

    private fun postRecoverySell(
        http: HttpClient,
        url: String,
    ) = post(http, url, "/markets/BTC-USDT/orders", orderBody("seller", "SELL", 1, price = 101))

    private fun postRecoveryCancel(
        http: HttpClient,
        url: String,
        orderId: OrderId,
    ) = post(
        http,
        url,
        "/markets/BTC-USDT/orders/${orderId.value}/cancel",
        """{"userId":"buyer","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}""",
    )

    private fun awaitRecoveryVerdict(
        context: ConfigurableApplicationContext,
        expected: OrderQueryRecoveryStatus,
    ): OrderQueryRecoveryVerdict {
        val worker = context.getBean(OrderQueryFeedWorker::class.java)
        var latest = worker.recoveryVerdict
        await("원장 대사 상태 $expected", { "마지막 대사 결과 $latest" }) {
            latest = worker.recoveryVerdict
            latest.status == expected
        }
        return latest
    }

    @Test
    fun `원장 대사는 잔고가 512개를 넘어도 다음 페이지까지 읽고 재개한다`() {
        val pageSize = OrderQuerySourceCodec.RECOVERY_PAGE_ROWS
        val expectedAccounts = pageSize + 1
        withTradingNodes("query-test", persistSettlements = true, maxFundingAccounts = 520) { harness ->
            val quote = AssetId("USDT")
            // 공통 준비의 두 지급을 포함해 잔고 한 페이지와 마지막 한 건을 만든다.
            for (index in 1 until pageSize) {
                val user = UserId("recovery-page-$index")
                val opening = OpeningBalance("opening-${user.value}", user, quote, Amount(1))
                val payload = DevelopmentBalanceCommandPayload(opening, "ledger-${user.value}", Instant.EPOCH)
                val command = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))
                assertEquals("PREPARED", harness.funds.request(command).code)
            }
            // 지급 응답을 받은 뒤에도 테스트 관찰용 사본은 갱신 중일 수 있다.
            await(
                "지급 이후 잔고 ${expectedAccounts}건 관측",
                { "관측 잔고 수=${harness.fundsSnapshot.get()?.financial?.balances?.size}" },
            ) {
                val financial = harness.fundsSnapshot.get()?.financial
                financial?.balances?.size == expectedAccounts
            }

            queryWas(harness, gatewayRoot = "recovery-balance-pages").use { context ->
                val ready = awaitRecoveryVerdict(context, OrderQueryRecoveryStatus.READY)
                assertEquals(expectedAccounts.toLong(), ready.ledgerThrough)
                assertTrue(harness.sourceReplies.recoverySuffixRead.get())
                val jdbc = harness.database.jdbc()
                val stored = jdbc.queryForObject("select count(*) from order_query.funds_ledger_batch", Long::class.java)
                assertEquals(expectedAccounts.toLong(), stored)
            }
        }
    }

    private fun withRestartedTradingNodes(
        harness: TradingHarness,
        expectedResultThrough: Long = 3L,
        expectSnapshot: Boolean = true,
        verify: () -> Unit,
    ) {
        harness.fundsSnapshot.set(null)
        val fundsRestored = AtomicBoolean()
        val matchingRestored = AtomicBoolean()
        val fundsSettings = harness.fundsSettings.copy(transport = harness.fundsSettings.transport.copy(recoverExisting = true))
        val matchingSettings = harness.matchingSettings.copy(transport = harness.matchingSettings.transport.copy(recoverExisting = true))
        val fundsNode =
            DevelopmentSplitTradingNode.start(
                fundsSettings,
                serviceDecorator = { adapter ->
                    val observed = observeFunds(adapter, fundsRestored) { _, state -> harness.fundsSnapshot.set(state) }
                    harness.sourceReplies.decorate(observed)
                },
            )
        fundsNode.use {
            val matchingNode =
                DevelopmentSplitTradingNode.start(
                    matchingSettings,
                    AeronSplitOrderDeliveryConnectionFactory,
                    harness.settlementGate,
                    serviceDecorator = { adapter -> observeSnapshotRestore(adapter, matchingRestored) },
                )
            matchingNode.use {
                await("같은 Archive의 양쪽 역할 복원") {
                    assertNull(fundsNode.error)
                    assertNull(matchingNode.error)
                    val recovered = harness.fundsSnapshot.get()
                    val streams = recovered?.results?.streams
                    fundsNode.tradingReady && matchingNode.tradingReady &&
                        streams?.single()?.resultThrough == expectedResultThrough
                }
                assertEquals(expectSnapshot, fundsRestored.get(), "자금 역할의 복원 경로")
                assertEquals(expectSnapshot, matchingRestored.get(), "매칭 역할의 복원 경로")
                verify()
                assertNull(fundsNode.error)
                assertNull(matchingNode.error)
            }
        }
    }

    private fun assertRecoveryLedgerTransactions(transactions: List<LedgerTransaction>) {
        val btc = AssetId("BTC")
        val usdt = AssetId("USDT")
        val debit = LedgerPostingSide.DEBIT
        val credit = LedgerPostingSide.CREDIT
        assertEquals(
            listOf(
                LedgerTransactionType.OPENING,
                LedgerTransactionType.OPENING,
                LedgerTransactionType.RESERVE,
                LedgerTransactionType.RESERVE,
                LedgerTransactionType.SETTLEMENT,
                LedgerTransactionType.RELEASE,
            ),
            transactions.map { it.transactionType },
        )
        assertEquals(
            listOf(
                listOf(
                    LedgerPosting("SYSTEM:USDT:DEVELOPMENT_FUNDING", usdt, debit, Amount(1_000)),
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", usdt, credit, Amount(1_000)),
                ),
                listOf(
                    LedgerPosting("SYSTEM:BTC:DEVELOPMENT_FUNDING", btc, debit, Amount(3)),
                    LedgerPosting("USER:seller:BTC:AVAILABLE", btc, credit, Amount(3)),
                ),
                listOf(
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", usdt, debit, Amount(300)),
                    LedgerPosting("USER:buyer:USDT:HOLD", usdt, credit, Amount(300)),
                ),
                listOf(
                    LedgerPosting("USER:seller:BTC:AVAILABLE", btc, debit, Amount(1)),
                    LedgerPosting("USER:seller:BTC:HOLD", btc, credit, Amount(1)),
                ),
                listOf(
                    LedgerPosting("USER:buyer:USDT:HOLD", usdt, debit, Amount(100)),
                    LedgerPosting("USER:buyer:BTC:AVAILABLE", btc, credit, Amount(1)),
                    LedgerPosting("USER:seller:BTC:HOLD", btc, debit, Amount(1)),
                    LedgerPosting("USER:seller:USDT:AVAILABLE", usdt, credit, Amount(100)),
                ),
                listOf(
                    LedgerPosting("USER:buyer:USDT:HOLD", usdt, debit, Amount(200)),
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", usdt, credit, Amount(200)),
                ),
            ),
            transactions.map { it.postings },
        )
        assertEquals(transactions.size, transactions.map { it.ledgerTransactionId }.toSet().size)
        assertEquals(transactions.size, transactions.map { it.sourceEventId }.toSet().size)
    }

    private fun readRecoveryTransactions(payload: String): List<LedgerTransaction> {
        val transactions = json.readTree(payload)
        return transactions.values().map { transaction ->
            val postings = transaction.path("postings").values()
            LedgerTransaction(
                ledgerTransactionId = transaction.path("id").asString(),
                sourceEventId = transaction.path("sourceEventId").asString(),
                transactionType = LedgerTransactionType.valueOf(transaction.path("type").asString()),
                occurredAt = Instant.parse(transaction.path("occurredAt").asString()),
                postings =
                    postings.map { posting ->
                        LedgerPosting(
                            posting.path("accountId").asString(),
                            AssetId(posting.path("assetId").asString()),
                            LedgerPostingSide.valueOf(posting.path("side").asString()),
                            Amount(posting.path("amount").longValue()),
                        )
                    },
            )
        }
    }

    /** 실제 source 2는 유지하고 QUERY Describe의 입력 계약 메타데이터만 1로 바꾸어 호환성 확인 경계를 시험한다. */
    @Test
    fun `계약 2 소스의 조회 Describe에 계약 1 메타데이터를 주입하면 준비와 ACK 전에 차단된다`() {
        withTradingNodes("query-test") { harness ->
            assertEquals(2, harness.fundsSettings.configuration.inputContractVersion)
            harness.sourceReplies.describeInputContractVersion.set(1)
            val blocked = CountDownLatch(1)
            val sourcesVerified = AtomicBoolean()
            queryWas(harness, decorate = { actual ->
                object : OrderQueryFeedStore by actual {
                    override fun verifySources(
                        admission: OrderQuerySourceBounds,
                        matching: Map<String, OrderQuerySourceBounds>,
                        financial: Map<String, Long>,
                        expectedBeforeRead: OrderQueryFeedProgress?,
                        expected: ArchiveWritePosition?,
                    ): OrderQueryFeedProgress {
                        sourcesVerified.set(true)
                        return actual.verifySources(admission, matching, financial, expectedBeforeRead, expected)
                    }

                    override fun block(reason: String) {
                        actual.block(reason)
                        blocked.countDown()
                    }
                }
            }).use { context ->
                assertTrue(blocked.await(10, TimeUnit.SECONDS), "주문이 없어도 source 입력 계약의 불일치를 차단해야 한다")
                HttpClient.newHttpClient().use { http ->
                    val query = getQuery(http, wasUrl(context), TradingIdentifiers.order(lineage, 1).value)
                    assertEquals(503, query.statusCode(), query.body())
                    assertEquals("QUERY_NOT_READY", json.readTree(query.body()).path("code").asString())
                    assertEquals("BLOCKED", json.readTree(query.body()).path("lifecycle").asString())
                }
                assertFalse(sourcesVerified.get(), "호환되지 않는 빈 소스를 조회 완료로 검증하면 안 된다")
                assertTrue(harness.sourceReplies.rewrittenDescriptions.get() > 0, "실제 QUERY Describe 전송에만 계약 1 메타데이터를 주입해야 한다")
                assertEquals(
                    "BLOCKED",
                    harness.database.jdbc().queryForObject("select lifecycle from order_query.query_progress", String::class.java),
                )
                assertEquals(0L, receiptCount(harness))
                assertEquals(0, harness.sourceReplies.acknowledgements.get())
                assertEquals(
                    0L,
                    harness.fundsSnapshot
                        .get()
                        ?.financial
                        ?.lastAdmissionSequence,
                )
                harness.sourceReplies.describeInputContractVersion.set(2)
                for ((endpoint, market) in listOf(harness.fundsEndpoint to null, harness.matchingEndpoint to "BTC-USDT")) {
                    OrderQuerySourceClient(endpoint, 10_000).use { source -> assertSourcePrefix(source, market, 0, 0) }
                }
            }
        }
    }

    @Test
    fun `계약 2 소스의 조회 Describe 메타데이터에 계약 1을 주입하고 DB 차단 쓰기를 잃어도 재연결 없이 재시도한다`() {
        withTradingNodes("query-test") { harness ->
            assertEquals(2, harness.fundsSettings.configuration.inputContractVersion)
            harness.sourceReplies.describeInputContractVersion.set(1)
            val blocked = CountDownLatch(1)
            val blockAttempts = AtomicInteger()
            val firstReason = AtomicReference<String>()
            val sameReason = AtomicBoolean()
            val sourcesVerified = AtomicBoolean()
            queryWas(harness, decorate = { actual ->
                object : OrderQueryFeedStore by actual {
                    override fun verifySources(
                        admission: OrderQuerySourceBounds,
                        matching: Map<String, OrderQuerySourceBounds>,
                        financial: Map<String, Long>,
                        expectedBeforeRead: OrderQueryFeedProgress?,
                        expected: ArchiveWritePosition?,
                    ): OrderQueryFeedProgress {
                        sourcesVerified.set(true)
                        return actual.verifySources(admission, matching, financial, expectedBeforeRead, expected)
                    }

                    override fun block(reason: String) {
                        if (blockAttempts.incrementAndGet() == 1) {
                            firstReason.set(reason)
                            throw OrderQueryUnavailableException("test: first block write is unavailable")
                        }
                        sameReason.set(reason == firstReason.get())
                        actual.block(reason)
                        blocked.countDown()
                    }
                }
            }).use { context ->
                assertTrue(blocked.await(10, TimeUnit.SECONDS), "첫 DB 쓰기 실패 뒤 차단 저장을 다시 시도해야 한다")
                assertEquals(2, blockAttempts.get())
                assertTrue(sameReason.get(), "처음 확인한 영구 충돌 이유를 재시도에도 유지해야 한다")
                assertEquals(1, harness.sourceReplies.descriptions.get(), "DB 차단 재시도는 소스 재연결을 시작하면 안 된다")
                assertTrue(harness.sourceReplies.rewrittenDescriptions.get() > 0)
                assertFalse(sourcesVerified.get())
                assertEquals(
                    "BLOCKED",
                    harness.database.jdbc().queryForObject("select lifecycle from order_query.query_progress", String::class.java),
                )
                HttpClient.newHttpClient().use { http ->
                    val query = getQuery(http, wasUrl(context), TradingIdentifiers.order(lineage, 1).value)
                    assertEquals(503, query.statusCode(), query.body())
                    assertEquals("QUERY_NOT_READY", json.readTree(query.body()).path("code").asString())
                    assertEquals("BLOCKED", json.readTree(query.body()).path("lifecycle").asString())
                }
                assertEquals(0L, receiptCount(harness))
                assertEquals(0, harness.sourceReplies.acknowledgements.get())
                assertEquals(
                    0L,
                    harness.fundsSnapshot
                        .get()
                        ?.queryAdmissions
                        ?.retiredThrough,
                )
                harness.sourceReplies.describeInputContractVersion.set(2)
                for ((endpoint, market) in listOf(harness.fundsEndpoint to null, harness.matchingEndpoint to "BTC-USDT")) {
                    OrderQuerySourceClient(endpoint, 10_000).use { source -> assertSourcePrefix(source, market, 0, 0) }
                }
            }
        }
    }

    @Test
    fun `실제 접수 원본의 DB 반영을 늦추면 최소 접수 순번 조회는 202이고 해제 뒤 주문이 보인다`() {
        withTradingNodes("query-test") { harness ->
            val gate = CallbackGate()
            try {
                queryWas(harness, decorate = { actual ->
                    object : OrderQueryFeedStore by actual {
                        override fun applyAdmission(
                            fact: FundsOrderDispatch,
                            canonicalPayload: ByteArray,
                        ): Long {
                            gate.pause()
                            return actual.applyAdmission(fact, canonicalPayload)
                        }
                    }
                }).use { context ->
                    val url = wasUrl(context)
                    HttpClient.newHttpClient().use { http ->
                        awaitEmptyReady(harness, http, url)
                        val accepted = submitSeller(http, url)
                        val orderId = json.readTree(accepted.body()).path("orderId").asString()
                        assertTrue(gate.reached.await(10, TimeUnit.SECONDS), "실제 접수 원본을 읽은 DB 적용 직전이어야 한다")
                        val pending = getQuery(http, url, orderId, 1)
                        assertEquals(202, pending.statusCode(), pending.body())
                        assertEquals("QUERY_CATCHING_UP", json.readTree(pending.body()).path("code").asString())
                        assertEquals(0L, json.readTree(pending.body()).path("coveredAdmissionSequence").longValue())
                        assertEquals(
                            0L,
                            harness.fundsSnapshot
                                .get()
                                ?.queryAdmissions
                                ?.retiredThrough,
                        )
                        assertEquals(0L, receiptCount(harness))
                        gate.release.countDown()
                        val caughtUp = awaitQuery(harness, http, url, orderId, "RESTING", 0, 3, 0)
                        assertEquals(1L, json.readTree(caughtUp.body()).path("coveredAdmissionSequence").longValue())
                        assertEquals(200, getQuery(http, url, orderId, 1).statusCode())
                    }
                }
            } finally {
                gate.release.countDown()
            }
        }
    }

    @Test
    fun `실제 DB 커밋의 응답을 잃어도 재확인 전 원본 ACK가 없고 재적용 영수증과 주문 값이 같다`() {
        withTradingNodes("query-test") { harness ->
            val committed = CountDownLatch(1)
            val saved = AtomicReference<Triple<FundsOrderDispatch, ByteArray, Long>>()
            val actualStore = AtomicReference<OrderQueryFeedStore>()
            val loseOnce = AtomicBoolean(true)
            try {
                queryWas(harness, decorate = { actual ->
                    actualStore.set(actual)
                    object : OrderQueryFeedStore by actual {
                        override fun applyAdmission(
                            fact: FundsOrderDispatch,
                            canonicalPayload: ByteArray,
                        ): Long {
                            val revision = actual.applyAdmission(fact, canonicalPayload)
                            if (loseOnce.compareAndSet(true, false)) {
                                saved.set(Triple(fact, canonicalPayload.copyOf(), revision))
                                harness.sourceReplies.pauseDescriptions.set(true)
                                committed.countDown()
                                throw IllegalStateException("test: DB committed but its result was lost")
                            }
                            return revision
                        }
                    }
                }).use { context ->
                    val url = wasUrl(context)
                    HttpClient.newHttpClient().use { http ->
                        awaitEmptyReady(harness, http, url)
                        val accepted = submitSeller(http, url)
                        val receipt = json.readTree(accepted.body())
                        val orderId = receipt.path("orderId").asString()
                        assertTrue(committed.await(10, TimeUnit.SECONDS), "제품 저장소가 실제 커밋을 마쳐야 한다")
                        awaitQueryStatus(harness, http, url, orderId, 503, "QUERY_NOT_READY")
                        assertEquals(1L, receiptCount(harness))
                        assertEquals(
                            1L,
                            harness.database.jdbc().queryForObject(
                                "select admission_through from order_query.feed_consumer",
                                Long::class.java,
                            ),
                        )
                        assertEquals(
                            0L,
                            harness.fundsSnapshot
                                .get()
                                ?.queryAdmissions
                                ?.retiredThrough,
                        )
                        assertEquals(
                            1,
                            harness.fundsSnapshot
                                .get()
                                ?.queryAdmissions
                                ?.entries
                                ?.size,
                        )

                        val (fact, payload, revision) = checkNotNull(saved.get())
                        assertEquals(revision, actualStore.get().applyAdmission(fact, payload), "같은 확정 원본의 재적용은 첫 영수증을 반환해야 한다")
                        assertEquals(1L, receiptCount(harness))
                        assertEquals(
                            revision,
                            harness.database.jdbc().queryForObject(
                                "select first_revision from order_query.source_receipt",
                                Long::class.java,
                            ),
                        )
                        val repeated = post(http, url, "/markets/BTC-USDT/orders", orderBody("seller", "SELL", 3))
                        assertEquals(202, repeated.statusCode(), repeated.body())
                        assertEquals(receipt.path("orderId").asString(), json.readTree(repeated.body()).path("orderId").asString())
                        assertEquals(1L, json.readTree(repeated.body()).path("admissionSequence").longValue())

                        harness.sourceReplies.pauseDescriptions.set(false)
                        val recovered = awaitQuery(harness, http, url, orderId, "RESTING", 0, 3, 0)
                        val body = json.readTree(recovered.body())
                        assertEquals(3L, body.path("initialQuantity").longValue())
                        assertEquals(100L, body.path("price").longValue())
                        await("확인한 DB cursor의 원본 ACK") {
                            harness.funds.poll()
                            harness.fundsSnapshot
                                .get()
                                ?.queryAdmissions
                                ?.retiredThrough == 1L
                        }
                        assertEquals(2L, receiptCount(harness), "접수와 매칭 원본이 각각 한 번만 저장되어야 한다")
                    }
                }
            } finally {
                harness.sourceReplies.pauseDescriptions.set(false)
            }
        }
    }

    @Test
    fun `실제 원본 Read 응답 유실은 cursor나 보존 범위를 앞당기지 않고 재검증 실패 뒤 복구한다`() {
        withTradingNodes("query-test") { assertSourceReplyLoss(it, acknowledge = false) }
    }

    @Test
    fun `실제 확정된 조회 ACK의 응답 유실은 저장된 cursor를 보존하고 재검증 실패 뒤 복구한다`() {
        withTradingNodes("query-test") { assertSourceReplyLoss(it, acknowledge = true) }
    }

    @Test
    fun `두 WAS에서 먼저 저장한 소비자가 원본을 회수해도 오래된 cursor의 PRUNED는 DB를 다시 읽어 복구한다`() {
        withTradingNodes("query-test") { harness ->
            val pause = CallbackGate()
            val armed = AtomicBoolean()
            val staleReturned = AtomicBoolean()
            val reread = CountDownLatch(1)
            val blocked = AtomicReference<String?>()
            try {
                queryWas(harness, gatewayRoot = "gateway-a", decorate = { actual ->
                    object : OrderQueryFeedStore by actual {
                        override fun verifySources(
                            admission: OrderQuerySourceBounds,
                            matching: Map<String, OrderQuerySourceBounds>,
                            financial: Map<String, Long>,
                            expectedBeforeRead: OrderQueryFeedProgress?,
                            expected: ArchiveWritePosition?,
                        ): OrderQueryFeedProgress {
                            val checked = actual.verifySources(admission, matching, financial, expectedBeforeRead, expected)
                            if (admission.issued == 1L && checked.admissionThrough == 0L) armed.set(true)
                            return checked
                        }

                        override fun progress(): OrderQueryFeedProgress {
                            val captured = actual.progress()
                            if (armed.compareAndSet(true, false)) {
                                assertEquals(0L, captured.admissionThrough)
                                pause.pause()
                                staleReturned.set(true)
                            } else if (staleReturned.get() && captured.admissionThrough == 1L) {
                                reread.countDown()
                            }
                            return captured
                        }

                        override fun block(reason: String) {
                            blocked.set(reason)
                            actual.block(reason)
                        }
                    }
                }).use { first ->
                    HttpClient.newHttpClient().use { http ->
                        val firstUrl = wasUrl(first)
                        awaitEmptyReady(harness, http, firstUrl)
                        val accepted = submitSeller(http, firstUrl)
                        val orderId = json.readTree(accepted.body()).path("orderId").asString()
                        assertTrue(pause.reached.await(10, TimeUnit.SECONDS), "WAS A는 소스 head 1을 확인한 뒤 DB cursor 0을 보유해야 한다")
                        queryWas(harness, gatewayRoot = "gateway-b").use { second ->
                            val secondUrl = wasUrl(second)
                            awaitQuery(harness, http, secondUrl, orderId, "RESTING", 0, 3, 0)
                            await("WAS B가 저장한 원본 1의 확정 ACK") {
                                harness.funds.poll()
                                harness.fundsSnapshot
                                    .get()
                                    ?.queryAdmissions
                                    ?.retiredThrough == 1L
                            }
                            harness.sourceReplies.observeNextRead.set(true)
                            pause.release.countDown()
                            assertTrue(harness.sourceReplies.observedRead.await(10, TimeUnit.SECONDS), "WAS A가 실제로 회수된 원본 1을 요청해야 한다")
                            assertTrue(reread.await(10, TimeUnit.SECONDS), "PRUNED 뒤 저장된 DB cursor 1을 다시 읽어야 한다")
                            awaitQuery(harness, http, firstUrl, orderId, "RESTING", 0, 3, 0)
                            awaitQuery(harness, http, secondUrl, orderId, "RESTING", 0, 3, 0)
                            assertNull(blocked.get(), "동일 consumer의 정상 경합을 영구 차단으로 분류하면 안 된다")
                            assertEquals(2L, receiptCount(harness))
                            assertEquals(
                                "READY",
                                harness.database.jdbc().queryForObject(
                                    "select lifecycle from order_query.query_progress",
                                    String::class.java,
                                ),
                            )
                        }
                    }
                }
            } finally {
                pause.release.countDown()
            }
        }
    }

    private class CallbackGate {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)

        fun pause() {
            reached.countDown()
            check(release.await(15, TimeUnit.SECONDS)) { "test callback was not released" }
        }
    }

    private fun observeShutdownProgress(
        service: ClusteredService,
        observed: CountDownLatch,
    ): ClusteredService {
        val codec = SplitOrderDeliveryCodec(2)
        return object : ClusteredService by service {
            override fun onSessionMessage(
                session: ClientSession?,
                timestamp: Long,
                buffer: DirectBuffer,
                offset: Int,
                length: Int,
                header: Header,
            ) {
                service.onSessionMessage(session, timestamp, buffer, offset, length, header)
                if (observed.count == 0L || length <= SplitOrderDeliveryCodec.HEADER_BYTES ||
                    buffer.getShort(offset + 4, ByteOrder.LITTLE_ENDIAN).toInt() != 88
                ) {
                    return
                }
                val request = ByteArray(length)
                buffer.getBytes(offset, request)
                val control = codec.decode(request).command as? SplitOrderDeliveryCommand.Control
                if (control?.command == BoundedTradingCommand.Progress) observed.countDown()
            }

            override fun doBackgroundWork(nowNs: Long): Int = service.doBackgroundWork(nowNs)
        }
    }

    /** 접수는 실제 callback으로 처리하고, 지정한 요청의 첫 승인 응답만 버린다. */
    private fun dropFirstAdmissionReply(
        service: ClusteredService,
        token: RequestToken,
        lostReceipt: AtomicReference<AdmissionReceipt?>,
    ): ClusteredService {
        val codec = SplitOrderDeliveryCodec(2)
        return object : ClusteredService by service {
            override fun onSessionMessage(
                session: ClientSession?,
                timestamp: Long,
                buffer: DirectBuffer,
                offset: Int,
                length: Int,
                header: Header,
            ) {
                if (session == null || lostReceipt.get() != null || length <= SplitOrderDeliveryCodec.HEADER_BYTES ||
                    buffer.getShort(offset + 4, ByteOrder.LITTLE_ENDIAN).toInt() != 88
                ) {
                    service.onSessionMessage(session, timestamp, buffer, offset, length, header)
                    return
                }
                val request = ByteArray(length)
                buffer.getBytes(offset, request)
                val control = codec.decode(request).command as? SplitOrderDeliveryCommand.Control
                val admission = control?.command as? BoundedTradingCommand.Admit
                if (admission?.token != token) {
                    service.onSessionMessage(session, timestamp, buffer, offset, length, header)
                    return
                }
                val droppingSession =
                    object : ClientSession by session {
                        override fun offer(
                            buffer: DirectBuffer,
                            offset: Int,
                            length: Int,
                        ): Long {
                            val bytes = ByteArray(length)
                            buffer.getBytes(offset, bytes)
                            val receipt = codec.decodeReply(bytes).control?.admission
                            if (receipt?.code != AdmissionCode.ACCEPTED) return session.offer(buffer, offset, length)
                            check(lostReceipt.compareAndSet(null, receipt)) { "첫 승인 응답만 버려야 한다" }
                            return 1L
                        }
                    }
                service.onSessionMessage(droppingSession, timestamp, buffer, offset, length, header)
            }

            override fun doBackgroundWork(nowNs: Long): Int = service.doBackgroundWork(nowNs)
        }
    }

    /** 실제 복제 callback 뒤 지정한 QUERY 응답만 유실시키거나 Describe 메타데이터를 바꾼다. 제품 훅은 없다. */
    private class SourceReplyGate {
        val acknowledgements = AtomicInteger()
        val ledgerAcknowledgements = AtomicInteger()
        val descriptions = AtomicInteger()
        val recoveryDescriptions = AtomicInteger()
        val recoverySuffixRead = AtomicBoolean()
        val describeInputContractVersion = AtomicInteger(2)
        val rewrittenDescriptions = AtomicInteger()
        val dropNextRead = AtomicBoolean()
        val dropNextAcknowledgement = AtomicBoolean()
        val dropNextSettlementAck = AtomicBoolean()
        val dropNextLedgerAcknowledgement = AtomicBoolean()
        val pauseDescriptions = AtomicBoolean()
        val dropped = CountDownLatch(1)
        val observeNextRead = AtomicBoolean()
        val observedRead = CountDownLatch(1)
        val rewriteRecovery = AtomicReference<((OrderQueryRecovery) -> OrderQueryRecovery)?>(null)
        private val codec = OrderQuerySourceCodec()

        fun decorate(actual: ClusteredService): ClusteredService =
            object : ClusteredService by actual {
                override fun onSessionMessage(
                    session: ClientSession?,
                    timestamp: Long,
                    buffer: DirectBuffer,
                    offset: Int,
                    length: Int,
                    header: Header,
                ) {
                    val command =
                        if (OrderQuerySourceCodec.isQueryFrame(buffer, offset, length)) {
                            val bytes = ByteArray(length)
                            buffer.getBytes(offset, bytes)
                            codec.decode(bytes).command
                        } else {
                            null
                        }
                    if (command is OrderQuerySourceCommand.Acknowledge) acknowledgements.incrementAndGet()
                    if (command is OrderQuerySourceCommand.AckLedger) ledgerAcknowledgements.incrementAndGet()
                    if (command == OrderQuerySourceCommand.Describe) descriptions.incrementAndGet()
                    val loseReply =
                        when (command) {
                            is OrderQuerySourceCommand.Read -> dropNextRead.compareAndSet(true, false)
                            is OrderQuerySourceCommand.Acknowledge -> dropNextAcknowledgement.compareAndSet(true, false)
                            is OrderQuerySourceCommand.AcknowledgeSettlements -> dropNextSettlementAck.compareAndSet(true, false)
                            is OrderQuerySourceCommand.AckLedger -> dropNextLedgerAcknowledgement.compareAndSet(true, false)
                            else -> false
                        }
                    if (loseReply) pauseDescriptions.set(true)
                    val loseDescription = command == OrderQuerySourceCommand.Describe && pauseDescriptions.get()
                    val rewrite = rewriteRecovery.get()
                    val replySession =
                        when {
                            loseReply || loseDescription -> {
                                null
                            }

                            command == OrderQuerySourceCommand.Describe && session != null && describeInputContractVersion.get() != 2 -> {
                                descriptorSession(session, describeInputContractVersion.get())
                            }

                            command is OrderQuerySourceCommand.DescribeRecovery && session != null && rewrite != null -> {
                                rewriteReply(session) { reply ->
                                    val recovery = reply.recovery
                                    if (recovery == null) reply else reply.copy(recovery = rewrite(recovery))
                                }
                            }

                            else -> {
                                session
                            }
                        }
                    actual.onSessionMessage(replySession, timestamp, buffer, offset, length, header)
                    if (command is OrderQuerySourceCommand.DescribeRecovery) {
                        recoveryDescriptions.incrementAndGet()
                        if (command.offset > 0) recoverySuffixRead.set(true)
                    }
                    if (loseReply) dropped.countDown()
                    if (command is OrderQuerySourceCommand.Read && command.from == 1L && observeNextRead.compareAndSet(true, false)) {
                        observedRead.countDown()
                    }
                }

                override fun doBackgroundWork(nowNs: Long): Int = actual.doBackgroundWork(nowNs)
            }

        /** QUERY Describe에만 적용한다. 실제 계약 2 소스와 POST gateway의 응답은 그대로 사용한다. */
        private fun descriptorSession(
            actual: ClientSession,
            inputContractVersion: Int,
        ): ClientSession =
            rewriteReply(actual) { described ->
                rewrittenDescriptions.incrementAndGet()
                described.copy(inputContractVersion = inputContractVersion)
            }

        private fun rewriteReply(
            actual: ClientSession,
            update: (OrderQuerySourceReply) -> OrderQuerySourceReply,
        ): ClientSession =
            object : ClientSession by actual {
                override fun offer(
                    buffer: DirectBuffer,
                    offset: Int,
                    length: Int,
                ): Long {
                    val bytes = ByteArray(length)
                    buffer.getBytes(offset, bytes)
                    val reply = codec.decodeReply(bytes)
                    val changed = codec.encodeReply(update(reply))
                    return actual.offer(UnsafeBuffer(changed), 0, changed.size)
                }
            }
    }

    /** 실제 결과 송신만 잠시 막아 매칭 사실과 자금 확정 사이의 관찰 구간을 만든다. */
    private class SettlementGate : SplitResultDeliveryConnectionFactory {
        val paused = AtomicBoolean()
        val pauseCancellations = AtomicBoolean()
        private val codec = SplitResultDeliveryCodec(2)

        override fun begin(
            endpoint: SplitOrderDeliveryEndpoint,
            timeoutNs: Long,
            onReply: (SplitResultDeliveryReply) -> Unit,
        ): SplitResultDeliveryConnectAttempt {
            val actual = AeronSplitResultDeliveryConnectionFactory.begin(endpoint, timeoutNs, onReply)
            return object : SplitResultDeliveryConnectAttempt {
                override fun poll(): SplitResultDeliveryConnection? =
                    actual.poll()?.let { connection ->
                        object : SplitResultDeliveryConnection by connection {
                            override fun offer(bytes: ByteArray): Long {
                                val pauseAll = paused.get()
                                if (!pauseAll && !pauseCancellations.get()) return connection.offer(bytes)
                                val pause =
                                    when (val command = codec.decode(bytes).command) {
                                        is SplitResultDeliveryCommand.Apply -> {
                                            pauseAll || command.result.input.isCancellation
                                        }

                                        is SplitResultDeliveryCommand.ApplyBatch -> {
                                            pauseAll ||
                                                command.results.any { it.input.isCancellation }
                                        }

                                        else -> {
                                            false
                                        }
                                    }
                                return if (pause) Publication.BACK_PRESSURED else connection.offer(bytes)
                            }
                        }
                    }

                override fun close() = actual.close()
            }
        }
    }

    private data class AppliedFundsInput(
        val command: BoundedTradingCommand,
        val reply: SplitOrderDeliveryReply,
    )

    private data class FundsAtLogPosition(
        val logPosition: Long,
        val state: FundsRoleRecoveryState,
    )

    private fun verifyRestoredFundsPosition(
        restored: FundsAtLogPosition,
        approval: SplitOrderDeliveryReply,
    ) {
        check(restored.logPosition == approval.appliedLogPosition) { "복원 상태와 주문 승인 위치가 다르다" }
        check(restored.state.financial.manifest.lineage == approval.lineage) { "복원 상태와 주문 승인 계보가 다르다" }
    }

    private fun verifyArchivedFundsInputs(
        archived: RecordedArchiveRead.Complete,
        archiveId: Long,
        successfulInputs: List<AppliedFundsInput>,
    ): List<BoundedTradingCommand> {
        val approval = successfulInputs.last().reply
        check(archived.recording.archiveId == archiveId && archived.startPosition == 0L) { "자금 Archive의 최초 범위를 확인할 수 없다" }
        check(archived.limitPosition == approval.appliedLogPosition && archived.consumedPosition == approval.appliedLogPosition) {
            "자금 Archive가 주문 승인 위치까지 읽히지 않았다"
        }
        val expected =
            successfulInputs.associateBy { input ->
                check(input.reply.role == TradingServiceRole.FUNDS && input.reply.lineage == approval.lineage)
                input.reply.appliedLogPosition
            }
        check(expected.size == successfulInputs.size)
        val commands = mutableListOf<BoundedTradingCommand>()
        val remaining = expected.toMutableMap()
        val orderCodec = SplitOrderDeliveryCodec(2)
        val resultCodec = SplitResultDeliveryCodec(2)
        for (frame in archived.inputs) {
            val bytes = frame.bytes
            if (UnsafeBuffer(bytes).getShort(4, ByteOrder.LITTLE_ENDIAN).toInt() != 88) {
                val command = resultCodec.decode(bytes).command
                check(command == SplitResultDeliveryCommand.DescribePeer || command is SplitResultDeliveryCommand.Progress)
                continue
            }
            val envelope = orderCodec.decode(bytes)
            val command = envelope.command
            if (command == SplitOrderDeliveryCommand.DescribePeer || command is SplitOrderDeliveryCommand.InitializeRole) continue
            check(command is SplitOrderDeliveryCommand.Control) { "지원하지 않는 전달 입력: $command" }
            val control = command.command
            if (control == BoundedTradingCommand.Progress || control is BoundedTradingCommand.Rotate) continue
            check(control is BoundedTradingCommand.Funding || control is BoundedTradingCommand.Admit) { "지원하지 않는 자금 입력: $control" }
            val input = checkNotNull(remaining.remove(frame.position)) { "확인되지 않은 자금 입력 위치 ${frame.position}" }
            check(input.reply.correlationId == envelope.correlationId && input.command == control) {
                "성공 응답과 Archive 자금 입력이 일치하지 않는다"
            }
            commands.add(control)
        }
        check(remaining.isEmpty()) { "Archive에 필요한 자금 입력이 없다: ${remaining.keys}" }
        return commands
    }

    private class TradingHarness(
        val database: OrderQueryTestDatabase,
        val basePort: Int,
        val fundsSettings: SplitTradingNodeSettings,
        val matchingSettings: SplitTradingNodeSettings,
        val fundsNode: DevelopmentSplitTradingNode,
        val matchingNode: DevelopmentSplitTradingNode,
        val fundsSnapshot: AtomicReference<FundsRoleRecoveryState?>,
        val funds: SplitOrderDeliveryClient,
        val fundsEndpoint: SplitOrderDeliveryEndpoint,
        val matchingEndpoint: SplitOrderDeliveryEndpoint,
        val settlementGate: SettlementGate,
        val sourceReplies: SourceReplyGate,
        val openingInputs: List<AppliedFundsInput>,
    ) {
        val marketId =
            fundsSettings.configuration.topology.fundsManifest.markets
                .single()
                .market.marketId.value

        private val gatewayOffsets = GATEWAY_OFFSETS.iterator()

        /** 직전에 종료한 WAS의 Aeron 응답 채널을 새 세션이 재사용하지 않도록 한다. */
        fun nextGatewayEndpoint(): String {
            check(gatewayOffsets.hasNext()) { "이 시험에서 확인한 WAS 응답 포트를 모두 사용했습니다" }
            return "127.0.0.1:${basePort + gatewayOffsets.nextInt()}"
        }

        companion object {
            val GATEWAY_OFFSETS = 32..47
        }
    }

    private fun withTradingNodes(
        consumerId: String? = null,
        sourceRestart: Boolean = false,
        feeRate: FeeRate = FeeRate.ZERO,
        takerFeeRate: FeeRate = feeRate,
        persistSettlements: Boolean = false,
        maxFundingAccounts: Int = 8,
        archiveQuery: Boolean = false,
        market: MarketDefinition? = null,
        sellerOpeningAmount: Long = 3,
        buyerOpeningAmount: Long = 1_000,
        restartableDatabase: Boolean = false,
        decorateFunds: (ClusteredService) -> ClusteredService = { it },
        verify: (TradingHarness) -> Unit,
    ) {
        val basePort = testSettings.availablePorts(gatewayOffsets = TradingHarness.GATEWAY_OFFSETS)
        val feeRates = MakerTakerFeeRates(makerFeeRate = feeRate, takerFeeRate = takerFeeRate)
        val manifest = testSettings.manifest(feeRates, maxFundingAccounts, market)
        val manifestFile = directory.resolve("manifest.bin").also { Files.write(it, BoundedTradingStateCodec().encodeManifest(manifest)) }
        val fundsSettings = settings(manifestFile, TradingServiceRole.FUNDS, basePort, consumerId, persistSettlements, archiveQuery)
        val matchingSettings = settings(manifestFile, TradingServiceRole.MATCHING, basePort, consumerId, persistSettlements, archiveQuery)
        val fundsSnapshot = AtomicReference<FundsRoleRecoveryState?>()
        val settlementGate = SettlementGate()
        val sourceReplies = SourceReplyGate()
        OrderQueryTestDatabase(
            socketTimeoutSeconds = if (archiveQuery) 2 else null,
            keepHostPortOnStop = restartableDatabase,
        ).use { database ->
            DevelopmentSplitTradingNode
                .start(
                    fundsSettings,
                    serviceDecorator = { adapter ->
                        val observed = observeFunds(adapter) { _, state -> fundsSnapshot.set(state) }
                        sourceReplies.decorate(decorateFunds(observed))
                    },
                ).use { fundsNode ->
                    DevelopmentSplitTradingNode
                        .start(
                            matchingSettings,
                            AeronSplitOrderDeliveryConnectionFactory,
                            settlementGate,
                        ).use { matchingNode ->
                            MediaDriver
                                .launch(
                                    MediaDriver
                                        .Context()
                                        .aeronDirectoryName(directory.resolve("setup-driver").toString())
                                        .dirDeleteOnStart(false)
                                        .dirDeleteOnShutdown(true)
                                        .threadingMode(ThreadingMode.SHARED),
                                ).use { driver ->
                                    fun endpoint(matching: Boolean) =
                                        SplitOrderDeliveryEndpoint(
                                            driver.aeronDirectoryName(),
                                            if (matching) {
                                                matchingSettings.matchingIngressEndpoints
                                            } else {
                                                fundsSettings.fundsIngressEndpoints
                                            },
                                            "127.0.0.1:0",
                                            if (matching) matchingSettings.clusterId else fundsSettings.clusterId,
                                            2,
                                        )
                                    SplitOrderDeliveryClient(endpoint(false), 10_000).use { funds ->
                                        SplitOrderDeliveryClient(endpoint(true), 10_000).use { matching ->
                                            for (client in listOf(matching, funds)) {
                                                assertEquals(
                                                    "INITIALIZED",
                                                    client
                                                        .request(
                                                            SplitOrderDeliveryCommand.InitializeRole(
                                                                fundsSettings.configuration.topologySha256,
                                                            ),
                                                        ).code,
                                                )
                                            }
                                        }
                                        val definition = manifest.markets.single().market
                                        val openingInputs =
                                            listOf(
                                                Triple("buyer", definition.quoteAssetId.value, buyerOpeningAmount),
                                                Triple("seller", definition.baseAssetId.value, sellerOpeningAmount),
                                            ).map { (user, asset, amount) ->
                                                val opening =
                                                    OpeningBalance("http-opening-$user", UserId(user), AssetId(asset), Amount(amount))
                                                val payload =
                                                    DevelopmentBalanceCommandPayload(opening, "http-opening-ledger-$user", Instant.EPOCH)
                                                val command = BoundedTradingCommand.Funding(payload)
                                                val reply = funds.request(SplitOrderDeliveryCommand.Control(command))
                                                assertEquals("PREPARED", reply.code)
                                                AppliedFundsInput(command, reply)
                                            }
                                        verify(
                                            TradingHarness(
                                                database,
                                                basePort,
                                                fundsSettings,
                                                matchingSettings,
                                                fundsNode,
                                                matchingNode,
                                                fundsSnapshot,
                                                funds,
                                                endpoint(false),
                                                endpoint(true),
                                                settlementGate,
                                                sourceReplies,
                                                openingInputs,
                                            ),
                                        )
                                        assertNull(fundsNode.error)
                                        assertNull(matchingNode.error)
                                        if (sourceRestart) {
                                            assertTrue(fundsNode.isClosed)
                                            assertTrue(matchingNode.isClosed)
                                        } else {
                                            assertFalse(fundsNode.isClosed)
                                            assertFalse(matchingNode.isClosed)
                                        }
                                    }
                                }
                        }
                }
        }
    }

    private fun queryWas(
        harness: TradingHarness,
        gatewayRoot: String = "gateway",
        requireRecoveryReady: Boolean = false,
        decorate: (OrderQueryFeedStore) -> OrderQueryFeedStore = { it },
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(ExchangeCoreApplication::class.java)
            .initializers({ context ->
                context.addBeanFactoryPostProcessor { factory ->
                    factory.addBeanPostProcessor(
                        object : BeanPostProcessor {
                            override fun postProcessAfterInitialization(
                                bean: Any,
                                beanName: String,
                            ): Any = if (bean is OrderQueryFeedStore) decorate(bean) else bean
                        },
                    )
                }
            })
            .run(
                *wasArguments(harness, true, gatewayRoot, requireRecoveryReady = requireRecoveryReady),
                "--logging.level.${OrderQueryFeedWorker::class.java.name}=WARN",
            )

    private fun wasUrl(context: ConfigurableApplicationContext): String =
        "http://127.0.0.1:${(context as ServletWebServerApplicationContext).webServer!!.port}"

    private fun receiptCount(harness: TradingHarness): Long =
        checkNotNull(harness.database.jdbc().queryForObject("select count(*) from order_query.source_receipt", Long::class.java))

    private fun awaitEmptyReady(
        harness: TradingHarness,
        http: HttpClient,
        url: String,
    ) {
        awaitQueryStatus(harness, http, url, TradingIdentifiers.order(lineage, 1).value, 404, "ORDER_NOT_FOUND_AS_OF")
    }

    private fun submitSeller(
        http: HttpClient,
        url: String,
        quantity: Long = 3,
    ): HttpResponse<String> {
        val epoch = post(http, url, "/channels/0/epoch", """{"userId":"seller","expectedEpoch":0}""")
        assertEquals(200, epoch.statusCode(), epoch.body())
        val accepted = post(http, url, "/markets/BTC-USDT/orders", orderBody("seller", "SELL", quantity))
        assertEquals(202, accepted.statusCode(), accepted.body())
        assertEquals(1L, json.readTree(accepted.body()).path("admissionSequence").longValue())
        return accepted
    }

    private fun assertSourceReplyLoss(
        harness: TradingHarness,
        acknowledge: Boolean,
    ) {
        val beforeSourceRead = CallbackGate()
        val pauseOnce = AtomicBoolean()
        try {
            queryWas(harness, decorate = { actual ->
                object : OrderQueryFeedStore by actual {
                    override fun verifySources(
                        admission: OrderQuerySourceBounds,
                        matching: Map<String, OrderQuerySourceBounds>,
                        financial: Map<String, Long>,
                        expectedBeforeRead: OrderQueryFeedProgress?,
                        expected: ArchiveWritePosition?,
                    ): OrderQueryFeedProgress {
                        if (pauseOnce.compareAndSet(true, false)) beforeSourceRead.pause()
                        return actual.verifySources(admission, matching, financial, expectedBeforeRead, expected)
                    }
                }
            }).use { context ->
                val url = wasUrl(context)
                HttpClient.newHttpClient().use { http ->
                    awaitEmptyReady(harness, http, url)
                    pauseOnce.set(true)
                    assertTrue(beforeSourceRead.reached.await(10, TimeUnit.SECONDS), "새 소스 head를 읽기 전에 수집 작업을 멈춰야 한다")
                    val accepted = submitSeller(http, url)
                    val orderId = json.readTree(accepted.body()).path("orderId").asString()
                    await("실제 매칭 결과와 자금 callback 확정") {
                        harness.funds.poll()
                        harness.fundsSnapshot
                            .get()
                            ?.results
                            ?.streams
                            ?.single()
                            ?.resultThrough == 1L
                    }
                    if (acknowledge) {
                        harness.sourceReplies.dropNextAcknowledgement.set(
                            true,
                        )
                    } else {
                        harness.sourceReplies.dropNextRead.set(true)
                    }
                    beforeSourceRead.release.countDown()
                    assertTrue(harness.sourceReplies.dropped.await(10, TimeUnit.SECONDS), "실제 소스 callback 뒤 응답을 잃어야 한다")
                    awaitQueryStatus(harness, http, url, orderId, 503, "QUERY_NOT_READY")
                    val expectedThrough = if (acknowledge) 1L else 0L
                    assertEquals(
                        expectedThrough,
                        harness.database.jdbc().queryForObject("select admission_through from order_query.feed_consumer", Long::class.java),
                    )
                    assertEquals(
                        expectedThrough,
                        harness.fundsSnapshot
                            .get()
                            ?.queryAdmissions
                            ?.retiredThrough,
                    )
                    assertEquals(
                        if (acknowledge) 0 else 1,
                        harness.fundsSnapshot
                            .get()
                            ?.queryAdmissions
                            ?.entries
                            ?.size,
                    )
                    assertEquals(if (acknowledge) 2L else 0L, receiptCount(harness))
                    val receiptsBefore =
                        harness.database.jdbc().queryForList(
                            "select source_kind, source_sequence, first_revision, encode(canonical_payload, 'hex') as payload " +
                                "from order_query.source_receipt order by source_kind, source_sequence",
                        )
                    OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { source ->
                        assertSourcePrefix(source, "BTC-USDT", 1, 0)
                    }
                    harness.sourceReplies.pauseDescriptions.set(false)
                    val recovered = awaitQuery(harness, http, url, orderId, "RESTING", 0, 3, 0)
                    assertEquals(1L, json.readTree(recovered.body()).path("coveredAdmissionSequence").longValue())
                    OrderQuerySourceClient(harness.matchingEndpoint, 10_000).use { source ->
                        await("응답 유실 뒤 양쪽 원본 ACK 복구") {
                            harness.funds.poll()
                            source
                                .request(OrderQuerySourceCommand.Describe)
                                .progress
                                .single()
                                .retiredThrough == 1L &&
                                harness.fundsSnapshot
                                    .get()
                                    ?.queryAdmissions
                                    ?.retiredThrough == 1L
                        }
                    }
                    assertEquals(2L, receiptCount(harness))
                    if (acknowledge) {
                        assertEquals(
                            receiptsBefore,
                            harness.database.jdbc().queryForList(
                                "select source_kind, source_sequence, first_revision, encode(canonical_payload, 'hex') as payload " +
                                    "from order_query.source_receipt order by source_kind, source_sequence",
                            ),
                            "ACK 결과 재확인은 이미 커밋한 원본과 첫 revision을 바꾸면 안 된다",
                        )
                    }
                }
            }
        } finally {
            beforeSourceRead.release.countDown()
            harness.sourceReplies.pauseDescriptions.set(false)
        }
    }

    private fun getQuery(
        http: HttpClient,
        url: String,
        orderId: String,
        minimum: Long = 0,
        marketId: String = "BTC-USDT",
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3/markets/$marketId/orders/$orderId?minAdmissionSequence=$minimum"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun HttpResponse<String>.orderIfReady(
        expectedOrderId: String,
        marketId: String = "BTC-USDT",
    ): JsonNode? {
        val status = statusCode()
        val payload = body()
        val contentType = headers().firstValue("Content-Type").orElse("").substringBefore(';')
        if (status == 503 && (payload.isBlank() || contentType == "text/html")) return null

        assertEquals("application/json", contentType, "HTTP $status $payload")
        val order = json.readTree(payload)
        val code = order.path("code").asString()
        if (status == 200) {
            assertEquals("ORDER_FOUND", code, payload)
            assertEquals(marketId, order.path("marketId").asString(), payload)
            assertEquals(expectedOrderId, order.path("orderId").asString(), payload)
            return order
        }

        when (status) {
            202 -> assertEquals("QUERY_CATCHING_UP", code, payload)
            404 -> assertEquals("ORDER_NOT_FOUND_AS_OF", code, payload)
            503 -> assertTrue(code == "QUERY_NOT_READY" || code == "QUERY_UNAVAILABLE", payload)
            else -> error("예상하지 못한 주문 조회 응답 HTTP $status $payload")
        }
        return null
    }

    private fun awaitQueryStatus(
        harness: TradingHarness,
        http: HttpClient,
        url: String,
        orderId: String,
        status: Int,
        code: String,
    ) {
        var last: HttpResponse<String>? = null
        await(
            "주문 조회 $status $code",
            {
                "마지막 응답 ${last?.statusCode()}: ${last?.body()} ${projectionDiagnostics(harness)}"
            },
        ) {
            harness.funds.poll()
            val response = getQuery(http, url, orderId)
            last = response
            response.statusCode() == status && json.readTree(response.body()).path("code").asString() == code
        }
    }

    private fun projectionDiagnostics(harness: TradingHarness): String {
        val source = harness.sourceReplies
        val workers =
            Thread
                .getAllStackTraces()
                .filterKeys { it.name == "order-query-archive" || it.name == "order-query-feed" }
                .entries
                .joinToString { (thread, frames) -> "${thread.name} ${thread.state} ${frames.take(12)}" }
        val progress =
            runCatching {
                val jdbc = harness.database.jdbc()
                jdbc.queryTimeout = 1
                jdbc.queryForList("select lifecycle, applied_revision, observed_revision from order_query.query_progress").toString()
            }.getOrElse { it.javaClass.simpleName }
        return "조회 원본 설명=${source.descriptions.get()}, ACK=${source.acknowledgements.get()}, " +
            "자금 오류=${harness.fundsNode.error}, 매칭 오류=${harness.matchingNode.error}, " +
            "조회 반영=$progress, 작업 스레드=$workers"
    }

    private fun wasArguments(
        harness: TradingHarness,
        queryEnabled: Boolean = false,
        gatewayRoot: String = "gateway",
        egressEndpoint: String = harness.nextGatewayEndpoint(),
        requireRecoveryReady: Boolean = false,
    ): Array<String> {
        val properties =
            harness.database.properties +
                mapOf(
                    "exchange.order-query.supported-markets" to harness.marketId,
                    "TRADING_GATEWAY_RUN_ROOT" to directory.resolve(gatewayRoot).toString(),
                    "TRADING_GATEWAY_INGRESS_ENDPOINTS" to harness.fundsSettings.fundsIngressEndpoints,
                    "TRADING_GATEWAY_EGRESS_ENDPOINT" to egressEndpoint,
                ) +
                if (queryEnabled) {
                    mapOf(
                        "exchange.order-query.consumer-id" to "query-test",
                        "exchange.order-query.matching-ingress" to "${harness.marketId}@0=127.0.0.1:${harness.basePort + 16}",
                    )
                } else {
                    emptyMap()
                } +
                if (requireRecoveryReady) {
                    mapOf("exchange.order-query.require-recovery-ready" to "true")
                } else {
                    emptyMap()
                }
        return (
            properties.map { (key, value) -> "--$key=$value" } +
                listOf("--server.port=0", "--spring.main.banner-mode=off", "--logging.level.root=ERROR")
        ).toTypedArray()
    }

    private fun orderBody(
        user: String,
        side: String,
        quantity: Long,
        epoch: Long = 1,
        price: Long = 100,
        sequence: Long = 1,
        timeInForce: TimeInForce = TimeInForce.GTC,
        expiresAt: Instant? = null,
    ): String {
        val expiryField = if (expiresAt == null) "" else ""","expiresAt":"$expiresAt""""
        return """{"userId":"$user","channel":0,"epoch":$epoch,"sequence":$sequence,"expectedConfigurationVersion":1,""" +
            """"side":"$side","orderType":"LIMIT","timeInForce":"$timeInForce","price":$price,"quantity":$quantity$expiryField}"""
    }

    private fun awaitQuery(
        harness: TradingHarness,
        http: HttpClient,
        url: String,
        orderId: String,
        state: String,
        filled: Long,
        remaining: Long,
        cancelled: Long,
        financialStatus: String = "APPLIED",
        pendingReason: String? = null,
        minimum: Long = 0,
    ): HttpResponse<String> {
        var last: HttpResponse<String>? = null
        await(
            "주문 $orderId 조회 $state",
            { "마지막 응답 ${last?.statusCode()}: ${last?.body()}, ${describeFunds(harness.fundsSnapshot.get())}" },
        ) {
            if (!harness.fundsNode.isClosed) harness.funds.poll()
            val response = getQuery(http, url, orderId, minimum, harness.marketId)
            last = response
            val body = response.orderIfReady(orderId, harness.marketId) ?: return@await false
            body.path("state").asString() == state &&
                body.path("filledQuantity").longValue(-1) == filled && body.path("remainingQuantity").longValue(-1) == remaining &&
                body.path("cancelledQuantity").longValue(-1) == cancelled && body.path("financialStatus").asString() == financialStatus &&
                (pendingReason == null || body.path("pendingReason").asString() == pendingReason)
        }
        return checkNotNull(last)
    }

    private fun describeFunds(saved: FundsRoleRecoveryState?): String {
        if (saved == null) return "자금 적용 상태 미관측"
        val resultSequences = saved.results?.streams?.map { it.resultThrough }
        val financial = saved.financial
        val reservations = financial.liveOrders.map { it.reservation }
        return "자금 결과 순번=$resultSequences, 잔고=${financial.balances}, 예약=$reservations, 수수료=${financial.feeRevenueByAsset}"
    }

    private fun await(
        description: String,
        detail: () -> String = { "" },
        ready: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() - deadline < 0) {
            if (ready()) return
            check(!Thread.currentThread().isInterrupted)
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10))
        }
        assertTrue(ready(), "$description 제한 시간 안에 완료되어야 한다. ${detail()}")
    }

    private fun assertFinalBalances(
        saved: FundsRoleRecoveryState,
        buyerQuote: Long = 900,
        sellerQuote: Long = 100,
    ) {
        val balances = saved.financial.balances.associateBy { it.userId.value to it.assetId.value }
        for ((user, asset, available) in listOf(
            Triple("buyer", "USDT", buyerQuote),
            Triple("buyer", "BTC", 1L),
            Triple("seller", "USDT", sellerQuote),
            Triple("seller", "BTC", 2L),
        )) {
            assertEquals(Balance(UserId(user), AssetId(asset), Amount(available), Amount(0)), balances[user to asset])
        }
    }

    private fun takeSnapshot(
        node: DevelopmentSplitTradingNode,
        control: SplitOrderDeliveryClient,
    ) {
        val context = node.consensusContext
        val before = context.snapshotCounter().get()
        assertTrue(node.requestSnapshot())
        await("${node.settings.role} 실제 snapshot 기록") {
            control.poll()
            assertNull(node.error)
            context.snapshotCounter().get() > before &&
                ClusterControl.ToggleState.get(context.controlToggleCounter()) == ClusterControl.ToggleState.NEUTRAL
        }
    }

    private fun assertSourcePrefix(
        source: OrderQuerySourceClient,
        market: String?,
        issued: Long,
        retired: Long,
    ) {
        val reply = source.request(OrderQuerySourceCommand.Describe)
        assertEquals("DESCRIBED", reply.code)
        val progress = reply.progress.single { it.market == market }
        assertEquals(issued, progress.issued)
        assertEquals(retired, progress.retiredThrough)
    }

    private fun observeSnapshotRestore(
        service: SplitTradingClusterAdapter,
        restored: AtomicBoolean,
    ): ClusteredService =
        object : ClusteredService by service {
            override fun onStart(
                cluster: Cluster,
                snapshotImage: Image?,
            ) {
                restored.set(snapshotImage != null)
                service.onStart(cluster, snapshotImage)
            }

            override fun doBackgroundWork(nowNs: Long): Int = service.doBackgroundWork(nowNs)
        }

    /** 테스트만 확정 callback 안에서 불변 사본을 만든다. WAS나 제품 관찰 API는 이 상태에 접근하지 않는다. */
    private fun observeFunds(
        service: SplitTradingClusterAdapter,
        restored: AtomicBoolean? = null,
        replayPosition: Long? = null,
        onCaptured: (Long, FundsRoleRecoveryState) -> Unit,
    ): ClusteredService =
        object : ClusteredService by service {
            private fun capture() {
                if (service.lifecycle == TradingLifecycle.RUNNING) {
                    onCaptured(service.appliedLogPosition, checkNotNull(SplitServiceInspection.funds(service)).fundsRecoveryState())
                }
            }

            override fun onStart(
                cluster: Cluster,
                snapshotImage: Image?,
            ) {
                restored?.set(snapshotImage != null)
                service.onStart(cluster, snapshotImage)
                if (replayPosition == null) capture()
            }

            override fun onSessionMessage(
                session: ClientSession?,
                timestamp: Long,
                buffer: DirectBuffer,
                offset: Int,
                length: Int,
                header: Header,
            ) {
                service.onSessionMessage(session, timestamp, buffer, offset, length, header)
                if (replayPosition == null || service.appliedLogPosition == replayPosition) capture()
            }

            override fun doBackgroundWork(nowNs: Long): Int = service.doBackgroundWork(nowNs)
        }

    private fun post(
        client: HttpClient,
        url: String,
        path: String,
        body: String,
    ): HttpResponse<String> =
        client.send(
            HttpRequest
                .newBuilder(URI.create("$url/api/trading/v3$path"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun settings(
        manifest: Path,
        role: TradingServiceRole,
        base: Int,
        consumerId: String? = null,
        persistSettlements: Boolean = false,
        archiveQuery: Boolean = false,
    ): SplitTradingNodeSettings =
        SplitClusterSettings(testSettings.settingsEnvironment(manifest, role, base, consumerId, persistSettlements, archiveQuery)).node()
}

internal fun SpringApplicationBuilder.guardMarketDataJdbc(
    attempts: AtomicInteger,
    denyJdbc: () -> Boolean,
): SpringApplicationBuilder =
    initializers({ context ->
        context.addBeanFactoryPostProcessor { factory ->
            factory.addBeanPostProcessor(
                object : BeanPostProcessor {
                    override fun postProcessAfterInitialization(
                        bean: Any,
                        beanName: String,
                    ): Any =
                        if (beanName == "dataSource" && bean is DataSource) {
                            MarketDataJdbcGuard(bean, denyJdbc, attempts)
                        } else {
                            bean
                        }
                },
            )
        }
    })

private class MarketDataJdbcGuard(
    private val target: DataSource,
    private val denyJdbc: () -> Boolean,
    private val attempts: AtomicInteger,
) : DelegatingDataSource(target),
    AutoCloseable {
    override fun getConnection(): Connection {
        checkAllowed()
        return super.getConnection()
    }

    override fun getConnection(
        username: String,
        password: String,
    ): Connection {
        checkAllowed()
        return super.getConnection(username, password)
    }

    private fun checkAllowed() {
        if (!denyJdbc()) return
        attempts.incrementAndGet()
        error("공개 시세 전달 WAS가 JDBC 연결을 요청했습니다")
    }

    override fun close() {
        (target as? AutoCloseable)?.close()
    }
}
