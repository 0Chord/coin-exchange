package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_ENTRIES
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.LEDGER_TOPIC
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.POSITION_TOPIC
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.createTopics
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.kafkaContainer
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.lineage
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.writeNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.locks.LockSupport
import kotlin.math.ceil
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Opt-in local comparison with six real Aeron members, product HTTP, and container-backed storage. */
@EnabledIfEnvironmentVariable(named = "EXCHANGE_LEDGER_COMPARISON", matches = "true")
class KafkaFundsLedgerComparisonTest {
    @TempDir
    lateinit var directory: Path

    private val json = JsonMapper.builder().build()

    @Test
    fun compareLedgerPaths() {
        val rate = System.getenv("EXCHANGE_LEDGER_COMPARISON_RATE")?.toInt() ?: 200
        val seconds = System.getenv("EXCHANGE_LEDGER_COMPARISON_SECONDS")?.toInt() ?: 5
        val mode = System.getenv("EXCHANGE_LEDGER_COMPARISON_MODE") ?: "both"
        val output = Path.of(System.getenv("EXCHANGE_LEDGER_COMPARISON_OUTPUT") ?: "build/reports/ledger-comparison")
        require(rate in 1..2_000 && seconds in 1..20 && rate * seconds <= 20_000)
        require(mode in setOf("archive", "kafka", "both"))
        Files.createDirectories(output)
        for (path in listOf("archive", "kafka").filter { mode == "both" || mode == it }) {
            val resultFile = output.resolve("$path-$rate.json")

            fun record(result: Map<String, Any?>) {
                Files.writeString(resultFile, json.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n")
            }
            if (path == "archive") {
                runPath(path, null, rate, seconds, ::record)
            } else {
                kafkaContainer().use { kafka ->
                    kafka.start()
                    createTopics(kafka.bootstrapServers)
                    runPath(path, kafka.bootstrapServers, rate, seconds, ::record)
                }
            }
            println("Ledger comparison: ${resultFile.toAbsolutePath()}")
        }
    }

    private fun runPath(
        path: String,
        brokers: String?,
        rate: Int,
        seconds: Int,
        record: (Map<String, Any?>) -> Unit,
    ) {
        val root = Files.createDirectory(directory.resolve(path))
        val settings = SplitTradingHttpTestSettings(root, lineage)
        val target = rate * seconds
        val warmup = minOf(200, target)
        val total = warmup + target * 2
        val original = settings.manifest(MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO), maxFundingAccounts = BUYERS + 1)
        val manifest =
            TradingClusterManifest(
                original.lineage,
                original.algorithmId,
                original.executionArtifactSha256,
                original.schemaSha256,
                original.configurationVersion,
                original.markets,
                original.limits.copy(
                    maxChannels = BUYERS + 1,
                    requestWindow = 4_096,
                    maxInboxEntries = total + BUYERS + 1,
                    maxBalanceKeys = (BUYERS + 1) * 2,
                    maxPendingOrders = 1_024,
                    maxActiveOrders = 1_024,
                    maxMarketPendingOrders = 1_024,
                    maxMarketActiveOrders = 1_024,
                ),
            )
        val manifestFile = root.resolve("manifest.bin")
        Files.write(manifestFile, BoundedTradingStateCodec().encodeManifest(manifest))
        val basePort = settings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val fundsEnvironment = nodeEnvironment(settings, manifestFile, basePort, TradingServiceRole.FUNDS)
        val matchingEnvironment = nodeEnvironment(settings, manifestFile, basePort, TradingServiceRole.MATCHING)
        val (funds, matching) =
            ArchiveReplayCluster.startBoth(
                SplitClusterSettings(fundsEnvironment).node(),
                SplitClusterSettings(matchingEnvironment).node(),
            )
        funds.use {
            matching.use {
                val nodeFiles =
                    funds.memberSettings.map { writeNodeSettings(root, fundsEnvironment, it) } +
                        matching.memberSettings.map { writeNodeSettings(root, matchingEnvironment, it) }
                OrderQueryTestDatabase(socketTimeoutSeconds = 2).use { database ->
                    val jdbc = database.jdbc()
                    initialize(funds, matching, total + 1)
                    val common =
                        database.properties +
                            mapOf(
                                "exchange.order-query.supported-markets" to "BTC-USDT",
                                "exchange.order-query.source" to "archive",
                                "exchange.order-query.consumer-id" to "ledger-comparison",
                                "exchange.order-query.archive-node-configs" to nodeFiles.joinToString(","),
                                "TRADING_GATEWAY_INGRESS_ENDPOINTS" to funds.settings.fundsIngressEndpoints,
                                "server.address" to "127.0.0.1",
                                "server.port" to "0",
                                "server.tomcat.threads.max" to "32",
                                "server.tomcat.threads.min-spare" to "4",
                                "spring.datasource.hikari.connection-timeout" to "1500",
                                "spring.datasource.hikari.validation-timeout" to "1000",
                                "spring.main.banner-mode" to "off",
                                "logging.level.root" to "ERROR",
                                "logging.level.${ArchiveOrderQueryFeedWorker::class.java.name}" to "WARN",
                            )
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { http ->
                        openWas(root, basePort, common, 0).use { seed ->
                            val url = url(seed)
                            for (user in listOf("seller") + (0 until BUYERS).map { "buyer$it" }) {
                                val epoch = request(url, "/channels/0/epoch", """{"userId":"$user","expectedEpoch":0}""")
                                assertEquals(200, http.send(epoch, HttpResponse.BodyHandlers.ofString()).statusCode())
                            }
                            val sell =
                                http.send(
                                    request(url, "/markets/BTC-USDT/orders", order("seller", "SELL", 1, total + 1)),
                                    HttpResponse.BodyHandlers.ofString(),
                                )
                            assertEquals(202, sell.statusCode(), sell.body())
                            waitThrough("seed ledger", SEED_THROUGH) { ledgerThrough(jdbc) }
                        }
                        val kafkaSettings =
                            if (brokers == null) {
                                emptyMap()
                            } else {
                                mapOf(
                                    "exchange.ledger-publication.bootstrap-servers" to brokers,
                                    "exchange.ledger-publication.ledger-topic" to LEDGER_TOPIC,
                                    "exchange.ledger-publication.position-topic" to POSITION_TOPIC,
                                    "exchange.ledger-publication.new-topics" to "true",
                                    "exchange.ledger-ingestion.enabled" to "true",
                                    "exchange.ledger-ingestion.bootstrap-servers" to brokers,
                                    "exchange.ledger-ingestion.ledger-topic" to LEDGER_TOPIC,
                                    "exchange.ledger-ingestion.cutover-through" to SEED_THROUGH.toString(),
                                )
                            }
                        openWas(root, basePort, common + kafkaSettings, 1).use { was ->
                            if (brokers != null) {
                                waitThrough("cutover", SEED_THROUGH) {
                                    jdbc.queryForObject(
                                        "select coalesce(max(ledger_through), 0) from order_query.kafka_funds_ledger_position",
                                        Long::class.java,
                                    ) ?: 0L
                                }
                            }
                            val monitor =
                                ProgressMonitor(
                                    funds.settings.endpoint(matching = false).copy(egressEndpoint = "127.0.0.1:0"),
                                    total + 1,
                                )
                            val ledger = StageProgress(SEED_THROUGH)
                            val paused = AtomicBoolean()
                            Executors.newVirtualThreadPerTaskExecutor().use { tasks ->
                                val observations =
                                    listOfNotNull(
                                        tasks.submit { monitor.observe() },
                                        tasks.submit {
                                            while (!monitor.closed.get()) {
                                                if (!paused.get()) {
                                                    try {
                                                        ledger.observe(ledgerThrough(jdbc))
                                                    } catch (_: org.springframework.dao.DataAccessException) {
                                                        // A brief interruption may invalidate the first connection after resume.
                                                    }
                                                }
                                                Thread.sleep(40)
                                            }
                                        },
                                        brokers?.let { tasks.submit { monitor.observeKafka(it) } },
                                    )
                                try {
                                    if (brokers != null) waitThrough("seed publication", SEED_THROUGH) { monitor.published.latest }
                                    val userSequences = LongArray(BUYERS) { 1 }
                                    val wasUrl = url(was)
                                    val warm = load(tasks, http, wasUrl, monitor, userSequences, warmup, rate)
                                    val beforeSteady = SEED_THROUGH + 2L * warm.orders
                                    waitThrough("warmup ledger", beforeSteady) { ledger.latest }
                                    if (brokers != null) waitThrough("warmup publication", beforeSteady) { monitor.published.latest }
                                    val steady = load(tasks, http, wasUrl, monitor, userSequences, target, rate)
                                    val beforeOutage = beforeSteady + 2L * steady.orders
                                    val savedAtWindowEnd = ledger.at(steady.windowEndNs)
                                    val publishedAtWindowEnd = monitor.published.at(steady.windowEndNs)
                                    val settledLedgerLowerBound = beforeSteady + 2L * steady.settledInWindow
                                    val savedAtDrain = ledger.latest
                                    val publishedAtDrain = monitor.published.latest
                                    waitThrough("steady ledger", beforeOutage, seconds = 180) { ledger.latest }
                                    if (brokers != null) waitThrough("steady publication", beforeOutage) { monitor.published.latest }

                                    var resumeStarted = 0L
                                    var outagePublished = 0L
                                    lateinit var outage: Load
                                    paused.set(true)
                                    try {
                                        database.whilePaused {
                                            outage = load(tasks, http, wasUrl, monitor, userSequences, target, rate)
                                            outagePublished = monitor.published.latest
                                            resumeStarted = System.nanoTime()
                                        }
                                    } finally {
                                        paused.set(false)
                                    }
                                    val expectedThrough = beforeOutage + 2L * outage.orders
                                    waitThrough("outage catch-up", expectedThrough, seconds = 180) { ledger.latest }
                                    val catchUpSeconds = (System.nanoTime() - resumeStarted) / 1_000_000_000.0
                                    verifyLedger(jdbc, expectedThrough)
                                    if (brokers != null) {
                                        waitThrough("outage publication", expectedThrough) { monitor.published.latest }
                                        assertEquals(expectedThrough, monitor.published.latest)
                                        val position =
                                            jdbc.queryForObject(
                                                "select ledger_through from order_query.kafka_funds_ledger_position",
                                                Long::class.java,
                                            )
                                        assertEquals(expectedThrough, position)
                                    }
                                    val counts = userSequences.map { it - 1 }
                                    val accepted = warm.orders + steady.orders + outage.orders
                                    assertEquals(accepted.toLong(), counts.sum())
                                    val report =
                                        linkedMapOf(
                                            "path" to path,
                                            "members" to listOf(funds.memberSettings.size, matching.memberSettings.size),
                                            "storageLevels" to funds.awaitLeader().node.storageLevels,
                                            "sourcePageEntries" to MAX_SOURCE_PAGE_ENTRIES,
                                            "rate" to rate,
                                            "seconds" to seconds,
                                            "warmup" to warm.summary(),
                                            "steady" to steady.summary() +
                                                mapOf(
                                                    "postgresLedgerPerSecond" to
                                                        (savedAtWindowEnd - ledger.at(steady.windowStartNs)) / steady.elapsedSeconds,
                                                    "postgresLagLowerBoundAtWindowEnd" to
                                                        maxOf(0, settledLedgerLowerBound - savedAtWindowEnd),
                                                    "postgresLagAtEngineDrain" to beforeOutage - savedAtDrain,
                                                    "kafkaLedgerPerSecond" to
                                                        brokers?.let {
                                                            (publishedAtWindowEnd - monitor.published.at(steady.windowStartNs)) /
                                                                steady.elapsedSeconds
                                                        },
                                                    "publishLagLowerBoundAtWindowEnd" to
                                                        brokers?.let {
                                                            maxOf(0, settledLedgerLowerBound - publishedAtWindowEnd)
                                                        },
                                                    "publishLagAtEngineDrain" to brokers?.let { beforeOutage - publishedAtDrain },
                                                ),
                                            "outage" to outage.summary() +
                                                mapOf(
                                                    "postgresLagBeforeResume" to expectedThrough - beforeOutage,
                                                    "kafkaLedgerThroughBeforeResume" to brokers?.let { outagePublished },
                                                    "catchUpSeconds" to catchUpSeconds,
                                                    "postgresCatchUpLedgerPerSecond" to (expectedThrough - beforeOutage) / catchUpSeconds,
                                                ),
                                            "finalLedgerThrough" to expectedThrough,
                                            "verifiedFinancialProjection" to false,
                                            "verifiedBalances" to false,
                                        )
                                    record(report)
                                    val projectionStarted = System.nanoTime()
                                    verifyFinancialProjection(jdbc, accepted + 1L)
                                    val withFinancial =
                                        report +
                                            mapOf(
                                                "verifiedFinancialProjection" to true,
                                                "financialAuditSecondsAfterLedgerDrain" to
                                                    (System.nanoTime() - projectionStarted) / 1_000_000_000.0,
                                            )
                                    record(withFinancial)
                                    verifyBalances(jdbc, counts, total + 1, expectedThrough)
                                    record(
                                        withFinancial +
                                            mapOf(
                                                "verifiedBalances" to true,
                                                "balanceAuditSecondsAfterLedgerDrain" to
                                                    (System.nanoTime() - projectionStarted) / 1_000_000_000.0,
                                            ),
                                    )
                                } finally {
                                    monitor.closed.set(true)
                                    observations.forEach { it.get(15, TimeUnit.SECONDS) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun nodeEnvironment(
        settings: SplitTradingHttpTestSettings,
        manifest: Path,
        basePort: Int,
        role: TradingServiceRole,
    ) = settings.settingsEnvironment(manifest, role, basePort, archiveQuery = true) +
        mapOf(
            "SPLIT_TRANSFER_BATCH_ENABLED" to "true",
            "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "1048576",
            "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "1048576",
        )

    private fun initialize(
        funds: ArchiveReplayCluster,
        matching: ArchiveReplayCluster,
        makerQuantity: Int,
    ) {
        val initialize = SplitOrderDeliveryCommand.InitializeRole(funds.settings.configuration.topologySha256)
        SplitOrderDeliveryClient(matching.settings.endpoint(matching = true).copy(egressEndpoint = "127.0.0.1:0"), 10_000).use {
            assertEquals("INITIALIZED", it.request(initialize).code)
        }
        SplitOrderDeliveryClient(funds.settings.endpoint(matching = false).copy(egressEndpoint = "127.0.0.1:0"), 10_000).use { client ->
            assertEquals("INITIALIZED", client.request(initialize).code)
            for (user in listOf("seller") + (0 until BUYERS).map { "buyer$it" }) {
                val asset = if (user == "seller") "BTC" else "USDT"
                val amount = if (user == "seller") makerQuantity.toLong() else makerQuantity * 100L
                val balance = OpeningBalance("comparison-$user", UserId(user), AssetId(asset), Amount(amount))
                val payload = DevelopmentBalanceCommandPayload(balance, balance.preparationId, Instant.EPOCH)
                assertEquals("PREPARED", client.request(SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(payload))).code)
            }
        }
    }

    private fun openWas(
        root: Path,
        basePort: Int,
        common: Map<String, String>,
        slot: Int,
    ): ServletWebServerApplicationContext {
        val properties =
            common +
                mapOf(
                    "TRADING_GATEWAY_RUN_ROOT" to root.resolve("gateway-$slot").toString(),
                    "TRADING_GATEWAY_EGRESS_ENDPOINT" to "127.0.0.1:${basePort + 32 + slot}",
                )
        val args = properties.map { (key, value) -> "--$key=$value" }.toTypedArray()
        return SpringApplicationBuilder(ExchangeCoreApplication::class.java).run(*args) as ServletWebServerApplicationContext
    }

    private fun url(was: ServletWebServerApplicationContext) = "http://127.0.0.1:${checkNotNull(was.webServer).port}/api/trading/v3"

    private fun request(
        url: String,
        path: String,
        body: String,
    ): HttpRequest =
        HttpRequest
            .newBuilder(URI.create(url + path))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

    private fun order(
        user: String,
        side: String,
        sequence: Long,
        quantity: Int,
    ) = """{"userId":"$user","channel":0,"epoch":1,"sequence":$sequence,"expectedConfigurationVersion":1,
            "side":"$side","orderType":"LIMIT","timeInForce":"GTC","price":100,"quantity":$quantity}"""

    private data class Sample(
        val scheduled: Long,
        val sent: Long,
        val admitted: Long,
        val orderSequence: Long,
        val retries: Int,
    )

    private data class Load(
        val orders: Int,
        val windowStartNs: Long,
        val windowEndNs: Long,
        val settledInWindow: Int,
        val elapsedSeconds: Double,
        val newHttpOrdersPerSecond: Double,
        val admissionTps: Double,
        val engineSettlementTps: Double,
        val rateLimitedResponses: Int,
        val httpP99Ms: Double,
        val engineSettlementP99Ms: Double,
        val sendScheduleP99Ms: Double,
    ) {
        fun summary(): Map<String, Any> =
            mapOf(
                "orders" to orders,
                "elapsedSeconds" to elapsedSeconds,
                "newHttpOrdersPerSecond" to newHttpOrdersPerSecond,
                "admissionTps" to admissionTps,
                "engineSettlementTps" to engineSettlementTps,
                "rateLimitedResponses" to rateLimitedResponses,
                "httpP99Ms" to httpP99Ms,
                "engineSettlementP99Ms" to engineSettlementP99Ms,
                "sendScheduleP99Ms" to sendScheduleP99Ms,
            )
    }

    private fun load(
        tasks: ExecutorService,
        http: HttpClient,
        url: String,
        monitor: ProgressMonitor,
        userSequences: LongArray,
        count: Int,
        rate: Int,
    ): Load {
        val started = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)
        val endWindow = started + count * 1_000_000_000L / rate
        val calls =
            (0 until BUYERS).map { buyer ->
                tasks.submit(
                    Callable {
                        val samples = ArrayList<Sample>()
                        for (index in buyer until count step BUYERS) {
                            val schedule = started + index * 1_000_000_000L / rate
                            while (System.nanoTime() < schedule) LockSupport.parkNanos(schedule - System.nanoTime())
                            val send = System.nanoTime()
                            val request = request(url, "/markets/BTC-USDT/orders", order("buyer$buyer", "BUY", userSequences[buyer], 1))
                            var response = http.send(request, HttpResponse.BodyHandlers.ofString())
                            var retries = 0
                            while (response.statusCode() == 429 && System.nanoTime() - send < TimeUnit.SECONDS.toNanos(10)) {
                                retries++
                                Thread.sleep(5)
                                response = http.send(request, HttpResponse.BodyHandlers.ofString())
                            }
                            val arrived = System.nanoTime()
                            assertEquals(202, response.statusCode(), response.body())
                            val body = json.readTree(response.body())
                            assertEquals("ACCEPTED", body.path("status").asString())
                            val sequence = body.path("marketAdmissionSequence").asLong()
                            assertTrue(sequence > 1, response.body())
                            samples += Sample(schedule, send, arrived, sequence, retries)
                            userSequences[buyer]++
                        }
                        samples
                    },
                )
            }
        val samples = calls.flatMap { it.get(45, TimeUnit.SECONDS) }
        assertEquals(count, samples.map { it.orderSequence }.toSet().size)
        waitThrough("engine settlement", samples.maxOf { it.orderSequence }) { monitor.settled.get() }
        val settlementTimes = samples.map { checkNotNull(monitor.observed.get(it.orderSequence.toInt()).takeUnless { t -> t == 0L }) }
        val elapsedSeconds = (endWindow - started) / 1_000_000_000.0
        val settledInWindow = settlementTimes.count { it < endWindow }
        return Load(
            count,
            started,
            endWindow,
            settledInWindow,
            elapsedSeconds,
            samples.count { it.sent < endWindow } / elapsedSeconds,
            samples.count { it.admitted < endWindow } / elapsedSeconds,
            settledInWindow / elapsedSeconds,
            samples.sumOf { it.retries },
            p99(samples.map { it.admitted - it.sent }),
            p99(samples.zip(settlementTimes) { sample, at -> at - sample.sent }),
            p99(samples.map { it.sent - it.scheduled }),
        )
    }

    private fun p99(nanos: List<Long>): Double = nanos.sorted()[ceil(nanos.size * 0.99).toInt() - 1] / 1_000_000.0

    private fun ledgerThrough(jdbc: JdbcTemplate): Long =
        jdbc.queryForObject("select coalesce(max(sequence), 0) from order_query.funds_ledger_batch", Long::class.java) ?: 0L

    private fun waitThrough(
        label: String,
        expected: Long,
        seconds: Long = 45,
        observe: () -> Long,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        var actual = observe()
        while (actual < expected && System.nanoTime() < deadline) {
            Thread.sleep(10)
            actual = observe()
        }
        assertTrue(actual >= expected, "$label needed $expected but reached $actual")
    }

    private fun verifyLedger(
        jdbc: JdbcTemplate,
        through: Long,
    ) {
        val row =
            jdbc.queryForMap(
                "select count(*) as records, min(sequence) as first, max(sequence) as last from order_query.funds_ledger_batch",
            )
        assertEquals(through, row["records"])
        assertEquals(1L, row["first"])
        assertEquals(through, row["last"])
    }

    private fun verifyBalances(
        jdbc: JdbcTemplate,
        byBuyer: List<Long>,
        makerQuantity: Int,
        through: Long,
    ) {
        waitThrough("balance projection", through, seconds = 300) {
            jdbc.queryForObject("select max(projected_through) from order_query.balance_progress", Long::class.java) ?: 0L
        }
        val balances =
            jdbc
                .queryForList("select user_id, asset_id, available, reserved from order_query.balance_projection")
                .associate { ("${it["user_id"]}/${it["asset_id"]}") to (it["available"] to it["reserved"]) }
        val total = byBuyer.sum()
        assertEquals(0L to (makerQuantity - total), balances["seller/BTC"])
        assertEquals(total * 100L to 0L, balances["seller/USDT"])
        for ((buyer, count) in byBuyer.withIndex()) {
            if (count > 0) assertEquals(count to 0L, balances["buyer$buyer/BTC"])
            assertEquals((makerQuantity * 100L - count * 100L) to 0L, balances["buyer$buyer/USDT"])
        }
    }

    private fun verifyFinancialProjection(
        jdbc: JdbcTemplate,
        through: Long,
    ) {
        waitThrough("financial projection", through, seconds = 300) {
            jdbc.queryForObject("select max(financial_through) from order_query.feed_stream", Long::class.java) ?: 0L
        }
        val row = jdbc.queryForMap("select matching_through, settlement_through, financial_through from order_query.feed_stream")
        assertEquals(mapOf("matching_through" to through, "settlement_through" to through, "financial_through" to through), row)
    }

    private class ProgressMonitor(
        private val endpoint: SplitOrderDeliveryEndpoint,
        possibleOrders: Int,
    ) {
        val closed = AtomicBoolean()
        val settled = AtomicLong()
        val published = StageProgress(0L)
        val observed = AtomicLongArray(possibleOrders + 1)

        fun observe() {
            val command = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Progress)
            SplitOrderDeliveryClient(endpoint, 10_000).use { client ->
                while (!closed.get()) {
                    val reply = client.request(command)
                    assertEquals("PROGRESS", reply.code)
                    val through =
                        checkNotNull(
                            reply.control
                                ?.markets
                                ?.single()
                                ?.settledResultThrough,
                        )
                    val now = System.nanoTime()
                    for (sequence in settled.get() + 1..through) observed.set(sequence.toInt(), now)
                    settled.set(through)
                    Thread.sleep(5)
                }
            }
        }

        fun observeKafka(brokers: String) {
            KafkaConsumer(
                mapOf(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to brokers,
                    ConsumerConfig.ISOLATION_LEVEL_CONFIG to "read_committed",
                    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
                ),
                StringDeserializer(),
                ByteArrayDeserializer(),
            ).use { consumer ->
                val partition = TopicPartition(POSITION_TOPIC, 0)
                consumer.assign(listOf(partition))
                consumer.seekToBeginning(listOf(partition))
                while (!closed.get()) {
                    for (record in consumer.poll(Duration.ofMillis(40))) {
                        published.observe(ByteBuffer.wrap(record.value()).getLong(Long.SIZE_BYTES))
                    }
                }
            }
        }
    }

    private class StageProgress(
        initial: Long,
    ) {
        private data class Reading(
            val sequence: Long,
            val timeNs: Long,
        )

        private val readings = ConcurrentLinkedQueue<Reading>().apply { add(Reading(initial, System.nanoTime())) }

        @Volatile
        var latest = initial
            private set

        fun observe(sequence: Long) {
            check(sequence >= latest)
            if (sequence == latest) return
            readings.add(Reading(sequence, System.nanoTime()))
            latest = sequence
        }

        fun at(timeNs: Long): Long = readings.last { it.timeNs <= timeNs }.sequence
    }

    private companion object {
        const val BUYERS = 16
        const val SEED_THROUGH = BUYERS + 2L
    }
}
