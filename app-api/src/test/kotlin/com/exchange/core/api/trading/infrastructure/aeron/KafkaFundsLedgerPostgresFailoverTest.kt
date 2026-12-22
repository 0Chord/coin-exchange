package com.exchange.core.api.trading.infrastructure.aeron

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.exchange.core.api.config.KafkaLedgerIngestionConfig
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerIngestionWorker
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.LEDGER_TOPIC
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.TradingNodes
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.admit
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
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveFundsLedgerPublication
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.api.trading.infrastructure.persistence.ProjectionInspection
import com.exchange.core.order.Side
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.RequestToken
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.mock.env.MockEnvironment
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KafkaFundsLedgerPostgresFailoverTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `PostgreSQL 대기 서버 승격 후 남아있는 Kafka 위치로 돌아가 반환과 다음 예약을 한 번씩 저장한다`() {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)

            PostgresLedgerFailoverCluster().use { postgres ->
                postgres.start()
                withTradingNodes(directory) { nodes ->
                    verifyFailover(postgres, nodes, brokers)
                }
            }
        }
    }

    private fun verifyFailover(
        postgres: PostgresLedgerFailoverCluster,
        nodes: TradingNodes,
        brokers: String,
    ) {
        val primaryJdbc = JdbcTemplate(postgres.primaryDataSource)
        val standbyJdbc = JdbcTemplate(postgres.standbyDataSource)
        val writerDataSource = postgres.writerDataSource()
        val jdbc = NamedParameterJdbcTemplate(writerDataSource)
        val namespace = OrderQueryNamespace(lineage, setOf(market.value))
        val query = PostgresOrderQueryStore(namespace, jdbc, DataSourceTransactionManager(writerDataSource))
        val feed = PostgresOrderQueryFeedStore(query, jdbc)
        val environment =
            MockEnvironment()
                .withProperty("exchange.order-query.source", "live")
                .withProperty("exchange.order-query.archive-node-configs", nodes.files.joinToString(","))
                .withProperty("exchange.ledger-ingestion.bootstrap-servers", brokers)
                .withProperty("exchange.ledger-ingestion.ledger-topic", LEDGER_TOPIC)

        val buyOrder =
            nodes.openFundsClient().use { funds ->
                prepareBalances(funds)
                val order = admit(funds, buyer, Side.BUY, quantity = 3, requestSequence = 1)
                admit(funds, seller, Side.SELL, quantity = 1, requestSequence = 1)
                order
            }

        publisher(nodes.settings, brokers, producer(brokers), newTopics = true).use { publication ->
            assertNull(publication.start())
            IngestionLog().use { log ->
                val worker = KafkaLedgerIngestionConfig().kafkaFundsLedgerIngestionWorker(environment, query, feed, jdbc)
                worker.use {
                    worker.start()
                    log.assertSeek(0)
                    val settlementRecords = publishThrough(publication, nodes, brokers, 5)
                    val afterSettlement = Position(nextOffset = settlementRecords.last().offset() + 1, ledgerThrough = 5)
                    awaitPosition(primaryJdbc, afterSettlement)
                    awaitPosition(standbyJdbc, afterSettlement)
                    assertEquals((1L..5L).toList(), ledgerSequences(standbyJdbc))

                    // 승격할 서버가 반환 커밋의 WAL 자체를 받지 못하게 한다.
                    val standbyWal = postgres.disconnectStandby()
                    val cancel = CancelIntent(market, buyOrder, 1)
                    val cancellation = SplitOrderDeliveryCommand.Cancel(RequestToken(buyer, 0, 1, 2), cancel)
                    nodes.openFundsClient().use { funds ->
                        assertEquals("ACCEPTED", funds.request(cancellation).code)
                    }
                    val releaseRecords = publishThrough(publication, nodes, brokers, 6)
                    val release = releaseRecords.last()
                    assertTrue(
                        release.offset() > afterSettlement.nextOffset,
                        "5번 뒤의 Kafka 제어 레코드가 오프셋을 차지한다",
                    )
                    awaitPosition(primaryJdbc, Position(nextOffset = release.offset() + 1, ledgerThrough = 6))
                    assertEquals((1L..6L).toList(), ledgerSequences(primaryJdbc))
                    assertEquals(
                        true,
                        primaryJdbc.queryForObject(
                            "select pg_current_wal_flush_lsn() > cast(? as pg_lsn)",
                            Boolean::class.javaObjectType,
                            standbyWal,
                        ),
                    )
                    assertEquals(standbyWal, postgres.standbyReceivePosition())
                    assertEquals(afterSettlement, readPosition(standbyJdbc))
                    assertEquals((1L..5L).toList(), ledgerSequences(standbyJdbc))

                    postgres.stopPrimary()
                    nodes.openFundsClient().use { funds ->
                        admit(funds, buyer, Side.BUY, quantity = 1, requestSequence = 3)
                    }
                    val reservationRecords = publishThrough(publication, nodes, brokers, 7)
                    val reservation = reservationRecords.last()
                    log.assertRetry(reservation.offset())
                    assertEquals(afterSettlement, readPosition(standbyJdbc))
                    postgres.promoteStandby()

                    log.assertSeek(afterSettlement.nextOffset)
                    awaitPosition(standbyJdbc, Position(nextOffset = reservation.offset() + 1, ledgerThrough = 7))
                    assertLedger(query, feed, reservationRecords)
                }
            }
        }
    }

    private fun publishThrough(
        publication: ArchiveFundsLedgerPublication,
        nodes: TradingNodes,
        brokers: String,
        sequence: Long,
    ): List<ConsumerRecord<String, ByteArray>> {
        val archivePosition = awaitLedgerPosition(nodes.settings, sequence)
        assertEquals(LedgerPublicationPosition(archivePosition, sequence), publication.publishThrough(archivePosition))
        return readCommittedRecords(brokers, LEDGER_TOPIC) { FundsLedgerBatchCodec.decode(it).sequence == sequence }
    }

    private fun assertLedger(
        query: PostgresOrderQueryStore,
        feed: PostgresOrderQueryFeedStore,
        records: List<ConsumerRecord<String, ByteArray>>,
    ) {
        val persisted =
            ProjectionInspection.ledgerPage(query, feed)
        val expectedSequences = (1L..7L).toList()
        assertEquals(expectedSequences, records.map { FundsLedgerBatchCodec.decode(it.value()).sequence })
        assertEquals(expectedSequences, persisted.map { it.sequence })
        for ((record, batch) in records.zip(persisted)) {
            assertContentEquals(record.value(), FundsLedgerBatchCodec.encode(batch), "승격한 DB의 ${batch.sequence}번 원장")
        }
        val transactions = persisted.map { it.transactions.single() }
        assertEquals(expectedTransactions(), transactions.map { it.transactionType to it.postings })
    }

    private fun awaitPosition(
        jdbc: JdbcTemplate,
        expected: Position,
    ) {
        val deadline = System.nanoTime() + timeout.toNanos()
        var current = readPosition(jdbc)
        while (current != expected && System.nanoTime() - deadline < 0) {
            Thread.sleep(20)
            current = readPosition(jdbc)
        }
        assertEquals(expected, current)
    }

    private fun readPosition(jdbc: JdbcTemplate): Position? =
        jdbc
            .query(
                "select next_offset, ledger_through from order_query.kafka_funds_ledger_position where namespace = ?",
                { row, _ -> Position(nextOffset = row.getLong("next_offset"), ledgerThrough = row.getLong("ledger_through")) },
                sourceKey,
            ).singleOrNull()

    private fun ledgerSequences(jdbc: JdbcTemplate): List<Long> =
        jdbc.query(
            "select sequence from order_query.funds_ledger_batch where namespace = ? order by sequence",
            { row, _ -> row.getLong("sequence") },
            sourceKey,
        )

    private data class Position(
        val nextOffset: Long,
        val ledgerThrough: Long,
    )

    private class IngestionLog : AutoCloseable {
        private val logger = LoggerFactory.getLogger(KafkaFundsLedgerIngestionWorker::class.java) as Logger
        private val previousLevel = logger.level
        private val events = LinkedBlockingQueue<ILoggingEvent>()
        private val appender =
            object : AppenderBase<ILoggingEvent>() {
                override fun append(event: ILoggingEvent) {
                    if (event.level.isGreaterOrEqual(Level.INFO)) events.add(event)
                }
            }

        init {
            logger.level = Level.INFO
            appender.start()
            logger.addAppender(appender)
        }

        fun assertSeek(offset: Long) {
            val event = nextEvent(includeRetries = false)
            assertTrue(event.formattedMessage.contains("Kafka 원장 저장을 시작합니다"), event.formattedMessage)
            assertEquals(listOf(sourceKey, offset), event.argumentArray.toList())
        }

        fun assertRetry(offset: Long) {
            val event = nextEvent(includeRetries = true)
            assertEquals(Level.WARN, event.level)
            assertTrue(event.formattedMessage.contains("Kafka 원장 저장 위치를 다시 확인합니다"), event.formattedMessage)
            assertEquals(listOf(sourceKey, LEDGER_TOPIC, offset), event.argumentArray.toList())
        }

        private fun nextEvent(includeRetries: Boolean): ILoggingEvent {
            val deadline = System.nanoTime() + timeout.toNanos()
            while (true) {
                val event =
                    assertNotNull(
                        events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS),
                        "Kafka 저장 작업의 로그가 없다",
                    )
                if (includeRetries || event.level != Level.WARN) return event
            }
        }

        override fun close() {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = previousLevel
        }
    }
}
