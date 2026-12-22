package com.exchange.core.api.trading.infrastructure.aeron

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.exchange.core.api.config.KafkaLedgerIngestionConfig
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerIngestionWorker
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerPublicationWorker
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.LEDGER_TOPIC
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.POSITION_TOPIC
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.TradingNodes
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.admit
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.archive
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.awaitLedgerPosition
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.buyer
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.createTopics
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.expectedTransactions
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.kafkaContainer
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.lineage
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.market
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.prepareBalances
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.producer
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.publisher
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.readCommittedRecords
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.seller
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.sourceKey
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.timeout
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.withTradingNodes
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveLedgerPublicationSource
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.persistence.PostgresFundsLedgerIngestionStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.api.trading.infrastructure.persistence.ProjectionInspection
import com.exchange.core.common.OrderId
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.order.Side
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.RequestToken
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.TopicPartitionInfo
import org.apache.kafka.common.Uuid
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.containers.Network
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.lifecycle.Startables
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KafkaFundsLedgerBrokerRecoveryTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `복제된 Kafka의 원장 파티션 리더가 죽으면 두 작업이 새 리더에서 이어간다`() {
        Network.newNetwork().use { network ->
            val clusterId = Uuid.randomUuid().toString()
            val voters = (1..3).joinToString(",") { "$it@ledger-broker-$it:9094" }
            val kafkaNodes =
                (1..3).associateWith { id ->
                    val host = "ledger-broker-$id"
                    kafkaContainer()
                        .withNetwork(network)
                        .withNetworkAliases(host)
                        .withCreateContainerCmdModifier { it.withHostName(host) }
                        .withEnv("CLUSTER_ID", clusterId)
                        .withEnv("KAFKA_NODE_ID", id.toString())
                        .withEnv("KAFKA_CONTROLLER_QUORUM_VOTERS", voters)
                        .withEnv("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "3")
                        .withEnv("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "2")
                        .withEnv("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "3")
                }
            try {
                Startables.deepStart(kafkaNodes.values.stream()).join()
                verifyBrokerElection(kafkaNodes)
            } finally {
                kafkaNodes.values.reversed().forEach { it.close() }
            }
        }
    }

    private fun verifyBrokerElection(kafkaNodes: Map<Int, KafkaContainer>) {
        val brokers = kafkaNodes.values.joinToString(",") { it.bootstrapServers }
        createTopics(brokers, replicas = 3, minInSyncReplicas = 2)
        val originalSource = kafkaSource(brokers)
        OrderQueryTestDatabase().use { database ->
            withTradingNodes(directory) { nodes ->
                val ledger = VerificationLedger(database, nodes)
                KafkaFundsLedgerPublicationWorker(
                    bootstrapServers = brokers,
                    ledgerTopic = LEDGER_TOPIC,
                    positionTopic = POSITION_TOPIC,
                    source =
                        ArchiveLedgerPublicationSource(
                            configuration = nodes.settings.configuration,
                            openSource = { archive(nodes.settings) },
                        ),
                    newTopics = true,
                ).use { publication ->
                    ledger.ingestion(brokers).use { ingestion ->
                        publication.start()
                        ingestion.start()
                        val release = cancelRemainder(nodes, partiallyFill(nodes))
                        val throughRelease = ledgerRecords(brokers, 6)
                        assertSaved(ledger.awaitSnapshot(6), originalSource, throughRelease, available = 900, hold = 0)
                        assertPublicationPosition(brokers, LedgerPublicationPosition(release, 6))

                        val oldLeader = awaitLedgerPartition(brokers) { it.isr().size == 3 }.leader().id()
                        val stopped = kafkaNodes.getValue(oldLeader)
                        stopped.dockerClient
                            .killContainerCmd(stopped.containerId)
                            .withSignal("KILL")
                            .exec()
                        assertFalse(stopped.isRunning)
                        awaitLedgerPartition(brokers) { it.leader().id() != oldLeader && it.isr().size == 2 }
                        assertEquals(originalSource, kafkaSource(brokers))

                        val reservation = reserveAgain(nodes)
                        val throughReservation = ledgerRecords(brokers, 7)
                        assertRecordsEqual(throughRelease.map { FundsLedgerBatchCodec.decode(it.value()) }, throughReservation.take(6))
                        assertPublicationPosition(brokers, LedgerPublicationPosition(reservation, 7))
                        assertSaved(ledger.awaitSnapshot(7), originalSource, throughReservation, available = 800, hold = 100)
                    }
                }
            }
        }
    }

    private fun awaitLedgerPartition(
        brokers: String,
        matches: (TopicPartitionInfo) -> Boolean,
    ): TopicPartitionInfo =
        admin(brokers).use { admin ->
            val deadline = System.nanoTime() + timeout.toNanos()
            do {
                val partition =
                    admin
                        .describeTopics(listOf(LEDGER_TOPIC))
                        .topicNameValues()
                        .getValue(LEDGER_TOPIC)
                        .get(timeout.toSeconds(), TimeUnit.SECONDS)
                        .partitions()
                        .single()
                val leader = partition.leader()
                if (leader != null && leader.id() >= 0 && matches(partition)) return@use partition
                Thread.sleep(100)
            } while (System.nanoTime() - deadline < 0)
            error("Kafka 원장 리더 및 동기 복제본 구성이 변경되지 않았습니다")
        }

    @Test
    fun `Kafka가 멈춘 동안 확정한 반환은 같은 로그로 브로커를 재시작하면 기존 DB에 이어서 저장된다`() {
        val hostPort = ServerSocket(0).use { it.localPort }
        kafkaContainer().withEnv("KAFKA_LOG_DIRS", "/var/lib/kafka/data").use { kafka ->
            // Docker는 동적 포트를 재시작 때 다시 배정한다. 실행 중인 두 작업이 같은 주소로 돌아오게 한다.
            kafka.portBindings = listOf("$hostPort:9092")
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            val originalSource = kafkaSource(brokers)

            OrderQueryTestDatabase().use { database ->
                withTradingNodes(directory) { nodes ->
                    val ledger = VerificationLedger(database, nodes)
                    val publication =
                        KafkaFundsLedgerPublicationWorker(
                            bootstrapServers = brokers,
                            ledgerTopic = LEDGER_TOPIC,
                            positionTopic = POSITION_TOPIC,
                            source =
                                ArchiveLedgerPublicationSource(
                                    configuration = nodes.settings.configuration,
                                    openSource = { archive(nodes.settings) },
                                ),
                            newTopics = true,
                        )
                    publication.use {
                        ledger.ingestion(brokers).use { ingestion ->
                            publication.start()
                            ingestion.start()
                            val buyOrder = partiallyFill(nodes)
                            val settlement = awaitLedgerPosition(nodes.settings, 5)
                            val stored = ledger.awaitSnapshot(5)
                            assertPublicationPosition(brokers, LedgerPublicationPosition(settlement, 5))
                            assertSaved(stored, originalSource, ledgerRecords(brokers, 5), available = 700, hold = 200)

                            val id = kafka.containerId
                            kafka.dockerClient
                                .stopContainerCmd(id)
                                .withTimeout(1)
                                .exec()
                            assertFalse(kafka.isRunning)
                            val release = cancelRemainder(nodes, buyOrder)
                            assertFalse(kafka.isRunning)
                            assertSnapshotEquals(stored, ledger.snapshot())
                            kafka.dockerClient.startContainerCmd(id).exec()

                            assertEquals(originalSource, kafkaSource(brokers))
                            val released = ledger.awaitSnapshot(6)
                            assertPublicationPosition(brokers, LedgerPublicationPosition(release, 6))
                            assertSaved(released, originalSource, ledgerRecords(brokers, 6), available = 900, hold = 0)

                            val reservation = reserveAgain(nodes)
                            val reserved = ledger.awaitSnapshot(7)
                            assertPublicationPosition(brokers, LedgerPublicationPosition(reservation, 7))
                            assertSaved(reserved, originalSource, ledgerRecords(brokers, 7), available = 800, hold = 100)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `로그가 없는 새 Kafka는 기존 DB 위치를 거절하고 Archive로 빈 검증 DB를 다시 만들 수 있다`() {
        OrderQueryTestDatabase().use { originalDatabase ->
            withTradingNodes(directory) { nodes ->
                val originalLedger = VerificationLedger(originalDatabase, nodes)
                val retained = saveThroughRelease(nodes, originalLedger)

                kafkaContainer().withEnv("CLUSTER_ID", Uuid.randomUuid().toString()).use { replacement ->
                    replacement.start()
                    val brokers = replacement.bootstrapServers
                    createTopics(brokers)
                    val newSource = kafkaSource(brokers)
                    val oldSource = assertNotNull(retained.position).source
                    assertEquals(oldSource.topic, newSource.topic)
                    assertNotEquals(oldSource.clusterId, newSource.clusterId)
                    assertNotEquals(oldSource.topicId, newSource.topicId)
                    assertEmptyTopics(brokers)
                    assertReplacementRejected(originalLedger, brokers, retained)

                    publisher(nodes.settings, brokers, producer(brokers), newTopics = true).use { replay ->
                        // 같은 이름의 새 토픽에 처음부터 재발행하고 기존 DB의 확정 분개와 대조한다.
                        val release = retained.batches.last().logPosition
                        assertNull(replay.start())
                        assertEquals(LedgerPublicationPosition(release, 6), replay.publishThrough(release))
                        val rebuilt = ledgerRecords(brokers, 6)
                        assertRecordsEqual(retained.batches, rebuilt)
                        assertPublicationPosition(brokers, LedgerPublicationPosition(release, 6))

                        // 기존 DB의 위치는 그대로 보존하고, 비어 있는 검증 DB에서 다시 읽는다.
                        OrderQueryTestDatabase().use { rebuiltDatabase ->
                            val rebuiltLedger = VerificationLedger(rebuiltDatabase, nodes)
                            rebuiltLedger.ingestion(brokers).use { ingestion ->
                                assertSnapshotEquals(Snapshot(null, emptyList()), rebuiltLedger.snapshot())
                                ingestion.start()
                                val released = rebuiltLedger.awaitSnapshot(6)
                                assertSaved(released, newSource, rebuilt, available = 900, hold = 0)

                                val reservation = reserveAgain(nodes)
                                assertEquals(LedgerPublicationPosition(reservation, 7), replay.publishThrough(reservation))
                                val reserved = rebuiltLedger.awaitSnapshot(7)
                                assertPublicationPosition(brokers, LedgerPublicationPosition(reservation, 7))
                                assertSaved(reserved, newSource, ledgerRecords(brokers, 7), available = 800, hold = 100)
                            }
                        }
                    }
                    assertSnapshotEquals(retained, originalLedger.snapshot())
                }
            }
        }
    }

    private fun partiallyFill(nodes: TradingNodes): OrderId =
        nodes.openFundsClient().use { funds ->
            prepareBalances(funds)
            val buyOrder = admit(funds, buyer, Side.BUY, quantity = 3, requestSequence = 1)
            admit(funds, seller, Side.SELL, quantity = 1, requestSequence = 1)
            buyOrder
        }

    private fun cancelRemainder(
        nodes: TradingNodes,
        buyOrder: OrderId,
    ): Long {
        val cancel = SplitOrderDeliveryCommand.Cancel(RequestToken(buyer, 0, 1, 2), CancelIntent(market, buyOrder, 1))
        nodes.openFundsClient().use { funds ->
            assertEquals("ACCEPTED", funds.request(cancel).code)
        }
        return awaitLedgerPosition(nodes.settings, 6)
    }

    private fun reserveAgain(nodes: TradingNodes): Long {
        nodes.openFundsClient().use { funds ->
            admit(funds, buyer, Side.BUY, quantity = 1, requestSequence = 3)
        }
        return awaitLedgerPosition(nodes.settings, 7)
    }

    private fun saveThroughRelease(
        nodes: TradingNodes,
        ledger: VerificationLedger,
    ): Snapshot =
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            val buyOrder = partiallyFill(nodes)
            awaitLedgerPosition(nodes.settings, 5)
            val release = cancelRemainder(nodes, buyOrder)
            publisher(nodes.settings, brokers, producer(brokers), newTopics = true).use { publication ->
                assertNull(publication.start())
                assertEquals(LedgerPublicationPosition(release, 6), publication.publishThrough(release))
                val source = kafkaSource(brokers)
                ledger.ingestion(brokers).use { ingestion ->
                    ingestion.start()
                    val saved = ledger.awaitSnapshot(6)
                    assertSaved(saved, source, ledgerRecords(brokers, 6), available = 900, hold = 0)
                    saved
                }
            }
        }

    private fun kafkaSource(brokers: String): LedgerIngestionSource =
        admin(brokers).use { admin ->
            val cluster = admin.describeCluster().clusterId().get(timeout.toSeconds(), TimeUnit.SECONDS)
            val description =
                admin
                    .describeTopics(listOf(LEDGER_TOPIC))
                    .topicNameValues()
                    .getValue(LEDGER_TOPIC)
                    .get(timeout.toSeconds(), TimeUnit.SECONDS)
            LedgerIngestionSource(cluster, LEDGER_TOPIC, description.topicId().toString(), description.partitions().single().partition())
        }

    private fun assertEmptyTopics(brokers: String) {
        val partitions = listOf(TopicPartition(LEDGER_TOPIC, 0), TopicPartition(POSITION_TOPIC, 0))
        admin(brokers).use { admin ->
            for (offset in listOf(OffsetSpec.earliest(), OffsetSpec.latest())) {
                val offsets = admin.listOffsets(partitions.associateWith { offset }).all().get(timeout.toSeconds(), TimeUnit.SECONDS)
                assertEquals(partitions.associateWith { 0L }, offsets.mapValues { it.value.offset() })
            }
        }
    }

    private fun admin(brokers: String): Admin = Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers))

    private fun assertReplacementRejected(
        ledger: VerificationLedger,
        brokers: String,
        retained: Snapshot,
    ) {
        val logger = LoggerFactory.getLogger(KafkaFundsLedgerIngestionWorker::class.java) as Logger
        val stopped = CompletableFuture<ILoggingEvent>()
        val appender =
            object : AppenderBase<ILoggingEvent>() {
                override fun append(event: ILoggingEvent) {
                    if (event.level == Level.ERROR && event.formattedMessage.contains("Kafka 원장 저장을 중단합니다")) {
                        stopped.complete(event)
                    }
                }
            }
        appender.start()
        logger.addAppender(appender)
        try {
            ledger.ingestion(brokers).use { ingestion ->
                ingestion.start()
                val event = stopped.get(timeout.toSeconds(), TimeUnit.SECONDS)
                assertEquals(listOf(sourceKey, LEDGER_TOPIC, 0, assertNotNull(retained.position).nextOffset), event.argumentArray.toList())
                val cause = assertNotNull(event.throwableProxy?.message)
                assertTrue(cause.contains("출처가 저장된 위치와 다릅니다"), cause)
                assertSnapshotEquals(retained, ledger.snapshot())
            }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    private fun ledgerRecords(
        brokers: String,
        through: Long,
    ): List<ConsumerRecord<String, ByteArray>> =
        readCommittedRecords(brokers, LEDGER_TOPIC) { FundsLedgerBatchCodec.decode(it).sequence >= through }.also { records ->
            assertEquals((1L..through).toList(), records.map { FundsLedgerBatchCodec.decode(it.value()).sequence })
        }

    private fun assertPublicationPosition(
        brokers: String,
        expected: LedgerPublicationPosition,
    ) {
        fun decode(value: ByteArray): LedgerPublicationPosition {
            assertEquals(2 * Long.SIZE_BYTES, value.size)
            val buffer = ByteBuffer.wrap(value)
            return LedgerPublicationPosition(buffer.long, buffer.long)
        }
        val records = readCommittedRecords(brokers, POSITION_TOPIC) { decode(it).ledgerSequence >= expected.ledgerSequence }
        assertEquals(expected, decode(records.last().value()))
    }

    private fun assertSaved(
        saved: Snapshot,
        source: LedgerIngestionSource,
        records: List<ConsumerRecord<String, ByteArray>>,
        available: Long,
        hold: Long,
    ) {
        val last = records.last()
        val position = LedgerIngestionPosition(source, nextOffset = last.offset() + 1, ledgerThrough = records.size.toLong())
        assertEquals(position, saved.position)
        assertRecordsEqual(saved.batches, records)
        val transactions = saved.batches.map { it.transactions.single() }
        assertEquals(expectedTransactions().take(records.size), transactions.map { it.transactionType to it.postings })

        fun balance(account: String): Long =
            transactions
                .flatMap { it.postings }
                .filter { it.accountId == account }
                .sumOf { if (it.side == LedgerPostingSide.CREDIT) it.amount.value else -it.amount.value }
        assertEquals(available, balance("USER:buyer:USDT:AVAILABLE"))
        assertEquals(hold, balance("USER:buyer:USDT:HOLD"))
    }

    private fun assertRecordsEqual(
        batches: List<FundsLedgerBatch>,
        records: List<ConsumerRecord<String, ByteArray>>,
    ) {
        assertEquals(records.size, batches.size)
        for ((batch, record) in batches.zip(records)) {
            assertContentEquals(FundsLedgerBatchCodec.encode(batch), record.value(), "PostgreSQL과 Kafka의 ${batch.sequence}번 분개")
        }
    }

    private fun assertSnapshotEquals(
        expected: Snapshot,
        actual: Snapshot,
    ) {
        assertEquals(expected.position, actual.position)
        assertEquals(expected.batches.size, actual.batches.size)
        for ((before, after) in expected.batches.zip(actual.batches)) {
            assertContentEquals(FundsLedgerBatchCodec.encode(before), FundsLedgerBatchCodec.encode(after), "${before.sequence}번 DB 분개")
        }
    }

    private data class Snapshot(
        val position: LedgerIngestionPosition?,
        val batches: List<FundsLedgerBatch>,
    )

    private class VerificationLedger(
        database: OrderQueryTestDatabase,
        private val nodes: TradingNodes,
    ) {
        private val dataSource = checkNotNull(database.jdbc().dataSource)
        private val jdbc = NamedParameterJdbcTemplate(dataSource)
        private val query =
            PostgresOrderQueryStore(OrderQueryNamespace(lineage, setOf(market.value)), jdbc, DataSourceTransactionManager(dataSource))
        private val feed = PostgresOrderQueryFeedStore(query, jdbc)
        private val store = PostgresFundsLedgerIngestionStore(query, feed, jdbc)

        init {
            Flyway
                .configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate()
        }

        fun ingestion(brokers: String): KafkaFundsLedgerIngestionWorker {
            val environment =
                MockEnvironment()
                    .withProperty("exchange.order-query.archive-node-configs", nodes.files.joinToString(","))
                    .withProperty("exchange.ledger-ingestion.bootstrap-servers", brokers)
                    .withProperty("exchange.ledger-ingestion.ledger-topic", LEDGER_TOPIC)
            return KafkaLedgerIngestionConfig().kafkaFundsLedgerIngestionWorker(environment, query, feed, jdbc)
        }

        fun snapshot(): Snapshot {
            val position = store.readPosition()
            val batches =
                ProjectionInspection.ledgerPage(query, feed)
            return Snapshot(position, batches)
        }

        fun awaitSnapshot(through: Long): Snapshot {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            do {
                val position = store.readPosition()
                if (position != null && position.ledgerThrough >= through) {
                    val saved = snapshot()
                    assertEquals(through, saved.position?.ledgerThrough)
                    assertEquals((1L..through).toList(), saved.batches.map { it.sequence })
                    return saved
                }
                Thread.sleep(100)
            } while (System.nanoTime() - deadline < 0)
            error("PostgreSQL에 ${through}번까지 저장되지 않았습니다. 최종 위치=${store.readPosition()}")
        }
    }
}
