package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.LEDGER_TOPIC
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.TradingNodes
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.admit
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.awaitLedgerPosition
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.buyer
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.createTopics
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.expectedTransactions
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.kafkaContainer
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.market
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.prepareBalances
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.producer
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.publisher
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.readCommittedRecords
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.seller
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.sourceKey
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.timeout
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.withTradingNodes
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveFundsLedgerPublication
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.api.trading.infrastructure.persistence.ProjectionInspection
import com.exchange.core.common.OrderId
import com.exchange.core.order.Side
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.RequestToken
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KafkaFundsLedgerCutoverTest {
    @TempDir
    lateinit var directory: Path

    private val json = JsonMapper.builder().build()
    private val archiveQuery =
        mapOf(
            "exchange.order-query.source" to "archive",
            "exchange.order-query.consumer-id" to "ledger-cutover-archive",
        )

    @Test
    fun `기존 BTC 원장을 5번까지 대조한 뒤 Kafka가 중복 없이 이어서 저장한다`() {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            OrderQueryTestDatabase().use { existing ->
                OrderQueryTestDatabase().use { comparison ->
                    withTradingNodes(directory) { nodes ->
                        HttpClient.newHttpClient().use { http ->
                            publisher(nodes.settings, brokers, producer(brokers), newTopics = true).use { publisher ->
                                verifyCutover(nodes, brokers, existing, comparison, http, publisher)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun verifyCutover(
        nodes: TradingNodes,
        brokers: String,
        existing: OrderQueryTestDatabase,
        comparison: OrderQueryTestDatabase,
        http: HttpClient,
        publisher: ArchiveFundsLedgerPublication,
    ) {
        val jdbc = existing.jdbc()
        val kafkaIngestion =
            mapOf(
                "exchange.ledger-ingestion.enabled" to "true",
                "exchange.ledger-ingestion.bootstrap-servers" to brokers,
                "exchange.ledger-ingestion.ledger-topic" to LEDGER_TOPIC,
            )
        val cutover =
            archiveQuery + kafkaIngestion +
                ("exchange.ledger-ingestion.cutover-through" to "5")
        assertNull(publisher.start())
        val (buyerOrder, reservationOrder) =
            openWas(existing, nodes, "direct", 0, archiveQuery).use { direct ->
                val order = prepareTrade(nodes)
                appendAbortedRecord(brokers)
                val prefix = publishLedger(publisher, nodes, brokers, 5)
                awaitBalance(http, direct, through = 5, available = 700, reserved = 200)
                awaitOrder(http, direct, order, "PARTIALLY_FILLED", "APPLIED")
                assertLedger(prefix, readLedger(direct))
                assertNull(readPosition(jdbc))

                openWas(comparison, nodes, "comparison", 1, kafkaIngestion).use { shadow ->
                    val shadowJdbc = comparison.jdbc()
                    await("비교 DB에 Kafka 원장 1~5번 반영") { readPosition(shadowJdbc) == prefix.last().after() }
                    assertLedger(prefix, readLedger(shadow))
                }

                // 취소된 트랜잭션만 지우면 첫 커밋 분개는 남아도 Kafka 시작 오프셋은 0보다 크다.
                discardAbortedPrefix(brokers, firstCommittedOffset = prefix.first().offset())
                openWas(existing, nodes, "handoff", 1, cutover).use { switching ->
                    // 원장 내용은 그대로 두고 Kafka 읽기 위치와 쓰기 권한만 커밋한다.
                    await("5번과 Kafka 재개 위치에 대한 전환 커밋") { readPosition(jdbc) == prefix.last().after() }
                    assertLedger(prefix, readLedger(switching))
                    awaitBalance(http, direct, through = 5, available = 700, reserved = 200)
                }

                // Kafka 저장 WAS를 전환 직후 닫아 6번 쓰기를 늦춘다. 기존 Archive WAS는 계속 실행한다.
                cancelRemainder(nodes, order)
                publishLedger(publisher, nodes, brokers, 6)
                awaitOrder(http, direct, order, "CANCELLED", "PENDING")
                assertLaggingBalance(http, direct, jdbc, observedThrough = 6)

                // 늦어진 금융 반영을 기다리는 동안에도 새 주문과 주문장 결과를 반영한다.
                val reservation = reserveAgain(http, direct)
                awaitLedgerPosition(nodes.settings, 7)
                awaitOrder(http, direct, reservation, "RESTING", "PENDING")
                awaitOrder(http, direct, order, "CANCELLED", "PENDING")
                assertLaggingBalance(http, direct, jdbc, observedThrough = 7)
                assertLedger(prefix, readLedger(direct))
                assertEquals(prefix.last().after(), readPosition(jdbc))
                order to reservation
            }

        openWas(existing, nodes, "resume", 0, cutover).use { resumed ->
            val release = ledgerRecords(brokers, 6)
            await("재기동한 Kafka 저장기의 6번 원장 커밋") { readPosition(jdbc) == release.last().after() }
            await("6번 반환만 잔고에 반영") {
                readProjectedBalance(jdbc) == mapOf("available" to 900L, "reserved" to 0L, "projected_through" to 6L)
            }
            awaitOrder(http, resumed, buyerOrder, "CANCELLED", "APPLIED")
            awaitOrder(http, resumed, reservationOrder, "RESTING", "PENDING")
            assertLedger(release, readLedger(resumed))

            val reservation = publishLedger(publisher, nodes, brokers, 7)
            await("재예약 7번 원장 커밋") { readPosition(jdbc) == reservation.last().after() }
            awaitOrder(http, resumed, buyerOrder, "CANCELLED", "APPLIED")
            awaitBalance(http, resumed, through = 7, available = 800, reserved = 100)
            assertLedger(reservation, readLedger(resumed))
        }

        val records = ledgerRecords(brokers, 7)
        openWas(existing, nodes, "verify", 0, cutover).use { restarted ->
            val duplicatePosition = redeliverReleaseAndReservation(brokers, records.takeLast(2))
            await("재기동 뒤 같은 반환·재예약 분개 재수신") { readPosition(jdbc) == duplicatePosition }
            awaitOrder(http, restarted, buyerOrder, "CANCELLED", "APPLIED")
            awaitOrder(http, restarted, reservationOrder, "RESTING", "APPLIED")
            awaitBalance(http, restarted, through = 7, available = 800, reserved = 100)
            assertLedger(records, readLedger(restarted))
        }
    }

    private fun reserveAgain(
        http: HttpClient,
        context: ServletWebServerApplicationContext,
    ): OrderId {
        val body =
            """
            {"userId":"buyer","channel":0,"epoch":1,"sequence":3,"expectedConfigurationVersion":1,
             "side":"BUY","orderType":"LIMIT","timeInForce":"GTC","price":100,"quantity":1}
            """.trimIndent()
        val baseUrl = "http://127.0.0.1:${checkNotNull(context.webServer).port}/api/trading/v3"
        val request =
            HttpRequest
                .newBuilder(URI.create("$baseUrl/markets/${market.value}/orders"))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(202, response.statusCode(), response.body())
        val receipt = json.readTree(response.body())
        assertEquals("ACCEPTED", receipt.path("status").asString())
        return OrderId(receipt.path("orderId").asString())
    }

    private fun appendAbortedRecord(brokers: String) {
        producer(brokers, transactionalId = "cutover-aborted-prefix").use { producer ->
            producer.initTransactions()
            producer.beginTransaction()
            producer.send(ProducerRecord(LEDGER_TOPIC, 0, sourceKey, byteArrayOf(0))).get(timeout.toSeconds(), TimeUnit.SECONDS)
            producer.abortTransaction()
        }
    }

    private fun discardAbortedPrefix(
        brokers: String,
        firstCommittedOffset: Long,
    ) {
        assertTrue(firstCommittedOffset > 0)
        val partition = TopicPartition(LEDGER_TOPIC, 0)
        Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
            val deletion = admin.deleteRecords(mapOf(partition to RecordsToDelete.beforeOffset(firstCommittedOffset)))
            val deleted = deletion.lowWatermarks().getValue(partition).get(timeout.toSeconds(), TimeUnit.SECONDS)
            assertEquals(firstCommittedOffset, deleted.lowWatermark())
        }
    }

    private fun redeliverReleaseAndReservation(
        brokers: String,
        records: List<ConsumerRecord<String, ByteArray>>,
    ): SavedPosition =
        producer(brokers, transactionalId = "cutover-ledger-redelivery").use { producer ->
            producer.initTransactions()
            producer.beginTransaction()
            val sent =
                records.map { record ->
                    producer.send(ProducerRecord(LEDGER_TOPIC, 0, record.key(), record.value()))
                }
            val lastOffset = sent.last().get(timeout.toSeconds(), TimeUnit.SECONDS).offset()
            producer.commitTransaction()
            SavedPosition(ledgerThrough = FundsLedgerBatchCodec.decode(records.last().value()).sequence, nextOffset = lastOffset + 1)
        }

    private fun prepareTrade(nodes: TradingNodes): OrderId =
        nodes.openFundsClient().use { funds ->
            prepareBalances(funds)
            val order = admit(funds, buyer, Side.BUY, quantity = 3, requestSequence = 1)
            admit(funds, seller, Side.SELL, quantity = 1, requestSequence = 1)
            order
        }

    private fun cancelRemainder(
        nodes: TradingNodes,
        order: OrderId,
    ) {
        nodes.openFundsClient().use { funds ->
            val intent = CancelIntent(market, order, 1)
            val command = SplitOrderDeliveryCommand.Cancel(RequestToken(buyer, 0, 1, 2), intent)
            assertEquals("ACCEPTED", funds.request(command).code)
        }
    }

    private fun publishLedger(
        publisher: ArchiveFundsLedgerPublication,
        nodes: TradingNodes,
        brokers: String,
        sequence: Long,
    ): List<ConsumerRecord<String, ByteArray>> {
        val position = awaitLedgerPosition(nodes.settings, sequence)
        assertEquals(LedgerPublicationPosition(position, sequence), publisher.publishThrough(position))
        return ledgerRecords(brokers, sequence)
    }

    private fun ledgerRecords(
        brokers: String,
        sequence: Long,
    ): List<ConsumerRecord<String, ByteArray>> =
        readCommittedRecords(brokers, LEDGER_TOPIC) { bytes -> FundsLedgerBatchCodec.decode(bytes).sequence == sequence }

    private data class SavedPosition(
        val ledgerThrough: Long,
        val nextOffset: Long,
    )

    private fun ConsumerRecord<String, ByteArray>.after(): SavedPosition =
        SavedPosition(FundsLedgerBatchCodec.decode(value()).sequence, offset() + 1)

    private fun readPosition(jdbc: JdbcTemplate): SavedPosition? =
        jdbc
            .query("select ledger_through, next_offset from order_query.kafka_funds_ledger_position") { row, _ ->
                SavedPosition(row.getLong("ledger_through"), row.getLong("next_offset"))
            }.singleOrNull()

    private fun readLedger(context: ConfigurableApplicationContext): List<FundsLedgerBatch> {
        val query = context.getBean(PostgresOrderQueryStore::class.java)
        val feed = context.getBean(PostgresOrderQueryFeedStore::class.java)
        return ProjectionInspection.ledgerPage(query, feed)
    }

    private fun assertLedger(
        records: List<ConsumerRecord<String, ByteArray>>,
        stored: List<FundsLedgerBatch>,
    ) {
        assertEquals((1L..records.size.toLong()).toList(), stored.map { it.sequence })
        for ((record, batch) in records.zip(stored)) {
            assertContentEquals(record.value(), FundsLedgerBatchCodec.encode(batch), "원장 ${batch.sequence}번의 내용과 Archive 위치")
        }
        val postings =
            stored.map { batch ->
                val transaction = batch.transactions.single()
                transaction.transactionType to transaction.postings
            }
        assertEquals(expectedTransactions().take(records.size), postings)
    }

    private fun openWas(
        database: OrderQueryTestDatabase,
        nodes: TradingNodes,
        name: String,
        gatewaySlot: Int,
        settings: Map<String, String>,
    ): ServletWebServerApplicationContext {
        val properties =
            database.properties +
                mapOf(
                    "exchange.order-query.supported-markets" to market.value,
                    "exchange.order-query.source" to "live",
                    "exchange.order-query.archive-node-configs" to nodes.files.joinToString(","),
                    "TRADING_GATEWAY_RUN_ROOT" to directory.resolve("gateway-$name").toString(),
                    "TRADING_GATEWAY_INGRESS_ENDPOINTS" to nodes.settings.fundsIngressEndpoints,
                    "TRADING_GATEWAY_EGRESS_ENDPOINT" to "127.0.0.1:${nodes.basePort + 32 + gatewaySlot}",
                    "server.address" to "127.0.0.1",
                    "server.port" to "0",
                    "server.tomcat.threads.max" to "8",
                    "server.tomcat.threads.min-spare" to "2",
                    "spring.main.banner-mode" to "off",
                    "logging.level.root" to "ERROR",
                ) + settings
        val args = properties.map { (key, value) -> "--$key=$value" }.toTypedArray()
        return SpringApplicationBuilder(ExchangeCoreApplication::class.java).run(*args) as ServletWebServerApplicationContext
    }

    private fun assertLaggingBalance(
        http: HttpClient,
        context: ServletWebServerApplicationContext,
        jdbc: JdbcTemplate,
        observedThrough: Long,
    ) {
        var last: HttpResponse<String>? = null
        await("원장 ${observedThrough}번을 관측하되 5번까지 반영", { "${last?.statusCode()} ${last?.body()}" }) {
            val response = get(http, context, "/users/buyer/balances/USDT")
            last = response
            val body = json.readTree(response.body())
            when (response.statusCode()) {
                200 -> {
                    assertEquals("BALANCE_FOUND", body.path("code").asString())
                    assertEquals(5L, body.path("asOfLedgerSequence").longValue())
                    assertEquals(700L, body.path("available").longValue())
                    assertEquals(200L, body.path("reserved").longValue())
                    false
                }

                202 -> {
                    assertEquals("QUERY_CATCHING_UP", body.path("code").asString())
                    assertEquals(5L, body.path("projectedThroughLedgerSequence").longValue())
                    assertFalse(body.has("available"), response.body())
                    assertFalse(body.has("reserved"), response.body())
                    val observed = body.path("observedLedgerSequence").longValue(-1L)
                    assertTrue(observed in 5L..observedThrough, response.body())
                    observed == observedThrough
                }

                else -> {
                    assertEquals(503, response.statusCode(), response.body())
                    assertTrue(body.path("code").asString() in setOf("QUERY_NOT_READY", "QUERY_UNAVAILABLE"), response.body())
                    assertFalse(body.has("available"), response.body())
                    assertFalse(body.has("reserved"), response.body())
                    false
                }
            }
        }
        assertEquals(
            mapOf("available" to 700L, "reserved" to 200L, "projected_through" to 5L),
            readProjectedBalance(jdbc),
        )
    }

    private fun readProjectedBalance(jdbc: JdbcTemplate): Map<String, Any?> =
        jdbc.queryForMap(
            """
            select balance.available, balance.reserved, progress.projected_through
            from order_query.balance_projection balance
            join order_query.balance_progress progress using (namespace)
            where balance.user_id = 'buyer' and balance.asset_id = 'USDT'
            """.trimIndent(),
        )

    private fun awaitBalance(
        http: HttpClient,
        context: ServletWebServerApplicationContext,
        through: Long,
        available: Long,
        reserved: Long,
    ) {
        awaitResponse(http, context, "/users/buyer/balances/USDT", "원장 $through 잔고 $available/$reserved") { body ->
            body.path("code").asString() == "BALANCE_FOUND" &&
                body.path("asOfLedgerSequence").longValue(-1L) == through &&
                body.path("available").longValue(-1L) == available &&
                body.path("reserved").longValue(-1L) == reserved
        }
    }

    private fun awaitOrder(
        http: HttpClient,
        context: ServletWebServerApplicationContext,
        order: OrderId,
        state: String,
        financialStatus: String,
    ) {
        awaitResponse(http, context, "/markets/BTC-USDT/orders/${order.value}", "주문 $state/$financialStatus") { body ->
            body.path("state").asString() == state && body.path("financialStatus").asString() == financialStatus
        }
    }

    private fun awaitResponse(
        http: HttpClient,
        context: ServletWebServerApplicationContext,
        path: String,
        description: String,
        matches: (JsonNode) -> Boolean,
    ) {
        var last: HttpResponse<String>? = null
        await(description, { "${last?.statusCode()} ${last?.body()}" }) {
            val response = get(http, context, path)
            last = response
            response.statusCode() == 200 && matches(json.readTree(response.body()))
        }
    }

    private fun get(
        http: HttpClient,
        context: ServletWebServerApplicationContext,
        path: String,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:${checkNotNull(context.webServer).port}/api/trading/v3$path"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun await(
        description: String,
        details: () -> String = { "" },
        ready: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() - deadline < 0L) {
            if (ready()) return
            Thread.sleep(25)
        }
        error("$description 실패. 마지막 상태: ${details()}")
    }
}
