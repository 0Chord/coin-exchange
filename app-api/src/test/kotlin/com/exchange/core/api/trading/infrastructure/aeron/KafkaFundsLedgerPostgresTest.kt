package com.exchange.core.api.trading.infrastructure.aeron

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.exchange.core.ExchangeCoreApplication
import com.exchange.core.api.config.OrderQueryArchiveNodes
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerIngestionWorker
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.LEDGER_TOPIC
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.TradingNodes
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.admit
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.awaitLedgerBatch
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
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.writeNodeSettings
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveFundsLedgerPublication
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryClient
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.api.trading.infrastructure.persistence.ProjectionInspection
import com.exchange.core.common.OrderId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.order.Side
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.ListOffsetsOptions
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.IsolationLevel
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.TransactionSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KafkaFundsLedgerPostgresTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `WAS는 실제 커밋된 원장과 다음 위치를 저장하고 재시작한 뒤 중복과 취소된 Kafka 기록을 처리한다`() {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            OrderQueryTestDatabase().use { database ->
                withTradingNodes(directory) { nodes ->
                    Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
                        verifyIngestion(database, nodes, brokers, admin)
                    }
                }
            }
        }
    }

    @Test
    fun `자금 리더가 Kafka 발행 전에 멈추면 새 리더의 Archive에서 반환과 후속 예약을 저장한다`(reporter: TestReporter) {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            OrderQueryTestDatabase().use { database ->
                withReplicatedFunds { funds, matching, nodes ->
                    Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
                        verifyFundsLeaderFailover(database, funds, matching, nodes, brokers, initialPosition(admin), reporter)
                    }
                }
            }
        }
    }

    private fun withReplicatedFunds(verify: (ArchiveReplayCluster, ArchiveReplayCluster, TradingNodes) -> Unit) {
        val testSettings = SplitTradingHttpTestSettings(directory, lineage)
        val fees = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)
        val manifest = directory.resolve("failover-manifest.bin")
        Files.write(manifest, BoundedTradingStateCodec().encodeManifest(testSettings.manifest(fees, maxFundingAccounts = 8)))
        val basePort = testSettings.availablePorts(ArchiveReplayCluster.additionalPortOffsets)
        val fundsEnvironment = testSettings.settingsEnvironment(manifest, TradingServiceRole.FUNDS, basePort, archiveQuery = true)
        val matchingEnvironment = testSettings.settingsEnvironment(manifest, TradingServiceRole.MATCHING, basePort, archiveQuery = true)
        val (funds, matching) =
            ArchiveReplayCluster.startBoth(
                SplitClusterSettings(fundsEnvironment).node(),
                SplitClusterSettings(matchingEnvironment).node(),
                replicateMatching = false,
            )
        funds.use {
            matching.use {
                val matchingSettings = matching.settings
                val files =
                    funds.memberSettings.map { writeNodeSettings(directory, fundsEnvironment, it) } +
                        matching.memberSettings.map { writeNodeSettings(directory, matchingEnvironment, it) }
                val initialize = SplitOrderDeliveryCommand.InitializeRole(funds.settings.configuration.topologySha256)
                val matchingEndpoint = matchingSettings.endpoint(matching = true).copy(egressEndpoint = "127.0.0.1:0")
                SplitOrderDeliveryClient(matchingEndpoint, 10_000).use { client ->
                    assertEquals("INITIALIZED", client.request(initialize).code)
                }
                val fundsEndpoint = matchingSettings.endpoint(matching = false).copy(egressEndpoint = "127.0.0.1:0")
                SplitOrderDeliveryClient(fundsEndpoint, 10_000).use { client ->
                    assertEquals("INITIALIZED", client.request(initialize).code)
                    verify(funds, matching, TradingNodes(funds.settings, client, files, basePort))
                }
                funds.assertHealthy()
                matching.assertHealthy()
            }
        }
    }

    private fun verifyFundsLeaderFailover(
        database: OrderQueryTestDatabase,
        funds: ArchiveReplayCluster,
        matching: ArchiveReplayCluster,
        nodes: TradingNodes,
        brokers: String,
        position: StoredPosition,
        reporter: TestReporter,
    ) {
        val jdbc = database.jdbc()
        val fundsEndpoint = matching.settings.endpoint(matching = false).copy(egressEndpoint = "127.0.0.1:0")
        val oldLeader = funds.awaitLeader()
        prepareBalances(nodes.funds)
        val buyOrder = admit(nodes.funds, buyer, Side.BUY, quantity = 3, requestSequence = 1)
        admit(nodes.funds, seller, Side.SELL, quantity = 1, requestSequence = 1)
        val settlementPosition = awaitLedgerPosition(oldLeader.node.settings, 5)
        val archive = OrderQueryArchiveNodes(funds.memberSettings, matching.memberSettings).openFundsSource()
        var observedRead: SplitArchiveRead? = null
        val source =
            object : SplitArchiveSource by archive {
                override fun readThrough(
                    afterPosition: Long,
                    throughPosition: Long,
                    consume: (RecordedApplicationFrame) -> Unit,
                ): SplitArchiveRead = archive.readThrough(afterPosition, throughPosition, consume).also { observedRead = it }
            }

        publisher(nodes.settings, brokers, producer(brokers), source, newTopics = true).use { publication ->
            assertNull(publication.start())
            assertEquals(LedgerPublicationPosition(settlementPosition, 5), publication.publishThrough(settlementPosition))
            assertEquals(oldLeader.term, observedRead?.leadershipTermId)
            IngestionLog().use { log ->
                VerificationWas(database, directory, nodes, brokers).start(log).use { was ->
                    log.assertSeek(0)
                    val afterSettlement = position.after(ledgerRecords(brokers, 5).last())
                    awaitPosition(jdbc, afterSettlement)
                    val cancel = SplitOrderDeliveryCommand.Cancel(RequestToken(buyer, 0, 1, 2), CancelIntent(market, buyOrder, 1))
                    SplitOrderDeliveryClient(fundsEndpoint, 10_000).use { client ->
                        assertEquals("ACCEPTED", client.request(cancel).code)
                    }
                    val release = awaitLedgerBatch(oldLeader.node.settings, 6)
                    val beforeStop = funds.awaitLeader()
                    assertEquals(oldLeader.memberId, beforeStop.memberId)
                    assertEquals(oldLeader.term, beforeStop.term)
                    assertTrue(beforeStop.committed >= release.logPosition && beforeStop.applied >= release.logPosition)

                    val beforePublication =
                        readCommittedRecords(brokers, LEDGER_TOPIC) { payload -> FundsLedgerBatchCodec.decode(payload).sequence >= 5 }
                    assertEquals((1L..5).toList(), beforePublication.map(::sequence))
                    assertEquals(afterSettlement, readPosition(jdbc))
                    assertLedger(was, beforePublication, expectedAvailable = 700, expectedHold = 200)
                    funds.stopLeader(beforeStop)
                    assertTrue(beforeStop.node.isClosed)
                    val newLeader = funds.awaitLeader(after = beforeStop)
                    reporter.publishEntry(
                        "자금 리더와 임기",
                        "${beforeStop.memberId}/${beforeStop.term} → ${newLeader.memberId}/${newLeader.term}",
                    )

                    assertEquals(LedgerPublicationPosition(release.logPosition, 6), publication.publishThrough(release.logPosition))
                    assertEquals(newLeader.term, observedRead?.leadershipTermId)
                    val throughRelease = ledgerRecords(brokers, 6)
                    assertContentEquals(FundsLedgerBatchCodec.encode(release), throughRelease.last().value())
                    val afterRelease = position.after(throughRelease.last())
                    awaitPosition(jdbc, afterRelease)
                    assertLedger(was, throughRelease, expectedAvailable = 900, expectedHold = 0)

                    SplitOrderDeliveryClient(fundsEndpoint, 10_000).use { client ->
                        admit(client, buyer, Side.BUY, quantity = 1, requestSequence = 3)
                    }
                    val reservation = awaitLedgerBatch(newLeader.node.settings, 7)
                    assertEquals(LedgerPublicationPosition(reservation.logPosition, 7), publication.publishThrough(reservation.logPosition))
                    assertEquals(newLeader.term, observedRead?.leadershipTermId)
                    val throughReservation = ledgerRecords(brokers, 7)
                    assertContentEquals(FundsLedgerBatchCodec.encode(release), throughReservation[5].value())
                    assertContentEquals(FundsLedgerBatchCodec.encode(reservation), throughReservation.last().value())
                    val afterReservation = position.after(throughReservation.last())
                    awaitPosition(jdbc, afterReservation)
                    assertLedger(was, throughReservation, expectedAvailable = 800, expectedHold = 100)
                    reporter.publishEntry(
                        "PostgreSQL 순번과 다음 Kafka 위치",
                        "5/${afterSettlement.nextOffset} → 6/${afterRelease.nextOffset} → 7/${afterReservation.nextOffset}",
                    )
                }
            }
        }
    }

    private fun verifyIngestion(
        database: OrderQueryTestDatabase,
        nodes: TradingNodes,
        brokers: String,
        admin: Admin,
    ) {
        val jdbc = database.jdbc()
        val fundsProperties = Properties()
        Files.newInputStream(nodes.files.first()).use(fundsProperties::load)
        val runtimeKeys = setOf("SPLIT_MODE", "SPLIT_FUNDS_INGRESS", "SPLIT_MATCHING_INGRESS")
        fundsProperties.keys.removeIf { it in runtimeKeys || it.toString().startsWith("FUNDING_") }
        val fundsConfig = directory.resolve("ledger-funds.properties")
        Files.newOutputStream(fundsConfig).use { fundsProperties.store(it, null) }
        val was = VerificationWas(database, directory, nodes.copy(files = listOf(fundsConfig)), brokers)
        val position = initialPosition(admin)
        prepareBalances(nodes.funds)
        val buyOrder = admit(nodes.funds, buyer, Side.BUY, quantity = 3, requestSequence = 1)
        admit(nodes.funds, seller, Side.SELL, quantity = 1, requestSequence = 1)

        val retained =
            publisher(nodes.settings, brokers, producer(brokers), newTopics = true).use { publication ->
                assertNull(publication.start())
                val release = verifyReleaseCommit(jdbc, was, nodes, brokers, buyOrder, position, publication)
                producer(brokers, transactionalId = "ledger-ingestion-test-input").use { extraProducer ->
                    extraProducer.initTransactions()
                    verifyRestart(jdbc, was, nodes, brokers, admin, position, publication, release, extraProducer)
                }
            }
        verifyInvalidStartingPositions(admin, jdbc, was, retained)
    }

    private fun verifyReleaseCommit(
        jdbc: JdbcTemplate,
        was: VerificationWas,
        nodes: TradingNodes,
        brokers: String,
        buyOrder: OrderId,
        position: StoredPosition,
        publication: ArchiveFundsLedgerPublication,
    ): ConsumerRecord<String, ByteArray> {
        val settlementPosition = awaitLedgerPosition(nodes.settings, 5)
        assertEquals(LedgerPublicationPosition(settlementPosition, 5), publication.publishThrough(settlementPosition))
        val throughSettlement = ledgerRecords(brokers, 5)
        val afterSettlement = position.after(throughSettlement.last())
        val pause = PauseAfterReleaseCommit(jdbc)
        return IngestionLog().use { log ->
            val releaseAfterClose =
                was.start(log, pause).use { first ->
                    log.assertSeek(0)
                    awaitPosition(jdbc, afterSettlement)
                    rejectReleasePositionWrite(jdbc)
                    val records =
                        try {
                            val cancel = CancelIntent(market, buyOrder, 1)
                            val command = SplitOrderDeliveryCommand.Cancel(RequestToken(buyer, 0, 1, 2), cancel)
                            nodes.openFundsClient().use { funds ->
                                assertEquals("ACCEPTED", funds.request(command).code)
                            }
                            val releasePosition = awaitLedgerPosition(nodes.settings, 6)
                            assertEquals(LedgerPublicationPosition(releasePosition, 6), publication.publishThrough(releasePosition))

                            val published = ledgerRecords(brokers, 6)
                            log.assertRetry(published.last().offset())
                            assertEquals(afterSettlement, readPosition(jdbc))
                            assertLedger(first, throughSettlement, expectedAvailable = 700, expectedHold = 200)
                            pause.arm()
                            published
                        } finally {
                            jdbc.execute("drop trigger reject_test_release_position on order_query.kafka_funds_ledger_position")
                            jdbc.execute("drop function order_query.reject_test_release_position()")
                        }

                    // WAS를 다시 시작하거나 Kafka에 재발행하지 않아도 같은 저장 작업이 DB 위치에서 6번을 다시 읽는다.
                    log.assertSeek(afterSettlement.nextOffset)
                    val release = records.last()
                    pause.awaitCommit()
                    assertEquals(position.after(release), readPosition(jdbc))
                    assertLedger(first, records, expectedAvailable = 900, expectedHold = 0)
                    // WAS를 닫을 때까지 저장 작업은 PostgreSQL 커밋 결과를 받지 못한다.
                    release
                }
            pause.assertWorkerInterrupted()
            releaseAfterClose
        }
    }

    private fun rejectReleasePositionWrite(jdbc: JdbcTemplate) {
        jdbc.execute(
            """
            create function order_query.reject_test_release_position() returns trigger language plpgsql as ${'$'}${'$'}
            begin
                if not exists (select 1 from order_query.funds_ledger_batch
                    where namespace = new.namespace and sequence = new.ledger_through) then
                    raise exception 'release position write arrived before the ledger insert';
                end if;
                raise exception 'release position write rejected after ledger insert';
            end;
            ${'$'}${'$'};
            create trigger reject_test_release_position before update on order_query.kafka_funds_ledger_position
                for each row when (new.ledger_through = 6) execute function order_query.reject_test_release_position();
            """.trimIndent(),
        )
    }

    private fun verifyRestart(
        jdbc: JdbcTemplate,
        was: VerificationWas,
        nodes: TradingNodes,
        brokers: String,
        admin: Admin,
        position: StoredPosition,
        publication: ArchiveFundsLedgerPublication,
        release: ConsumerRecord<String, ByteArray>,
        extraProducer: Producer<String, ByteArray>,
    ): RetainedAfterConflict {
        IngestionLog().use { log ->
            was.start(log).use { restarted ->
                val afterRelease = position.after(release)
                log.assertSeek(afterRelease.nextOffset)
                val duplicateOffset = appendCommitted(extraProducer, release.value())
                assertTrue(duplicateOffset > release.offset())
                val afterDuplicate = afterRelease.copy(nextOffset = duplicateOffset + 1)
                awaitPosition(jdbc, afterDuplicate)
                val throughRelease = ledgerRecords(brokers, 6)
                assertEquals(duplicateOffset, throughRelease.last().offset())
                val throughDuplicate = throughRelease.distinctBy(::sequence)
                assertLedger(restarted, throughDuplicate, expectedAvailable = 900, expectedHold = 0)

                val releaseBatch = FundsLedgerBatchCodec.decode(release.value())
                val invalidReservation =
                    FundsLedgerBatch(
                        lineage = lineage,
                        sequence = 7,
                        logPosition = releaseBatch.logPosition + 1,
                        transactions = releaseBatch.transactions,
                    )
                extraProducer.beginTransaction()
                val uncommittedOffset = append(extraProducer, FundsLedgerBatchCodec.encode(invalidReservation))
                nodes.openFundsClient().use { funds ->
                    admit(funds, buyer, Side.BUY, quantity = 1, requestSequence = 3)
                }
                val reservationPosition = awaitLedgerPosition(nodes.settings, 7)
                assertEquals(LedgerPublicationPosition(reservationPosition, 7), publication.publishThrough(reservationPosition))

                val readableEnd =
                    admin
                        .listOffsets(mapOf(partition to OffsetSpec.latest()), ListOffsetsOptions(IsolationLevel.READ_COMMITTED))
                        .partitionResult(partition)
                        .get(timeout.toSeconds(), TimeUnit.SECONDS)
                        .offset()
                assertEquals(uncommittedOffset, readableEnd, "열린 Kafka 트랜잭션이 뒤의 7번까지 가린다")
                assertEquals(afterDuplicate, readPosition(jdbc))
                assertLedger(restarted, throughDuplicate, expectedAvailable = 900, expectedHold = 0)
                extraProducer.abortTransaction()

                val records = ledgerRecords(brokers, 7)
                assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 6L, 7L), records.map(::sequence))
                assertTrue(records.last().offset() > uncommittedOffset)
                val afterReservation = position.after(records.last())
                awaitPosition(jdbc, afterReservation)
                val throughReservation = records.distinctBy(::sequence)
                assertLedger(restarted, throughReservation, expectedAvailable = 800, expectedHold = 100)

                val changedRelease =
                    FundsLedgerBatch(
                        lineage = lineage,
                        sequence = 6,
                        logPosition = releaseBatch.logPosition + 1,
                        transactions = releaseBatch.transactions,
                    )
                val conflictOffset = appendCommitted(extraProducer, FundsLedgerBatchCodec.encode(changedRelease))
                log.assertStopped(conflictOffset, "재전송 내용과 저장 내용이 다르다")
                assertEquals(afterReservation, readPosition(jdbc))
                assertLedger(restarted, throughReservation, expectedAvailable = 800, expectedHold = 100)
                return RetainedAfterConflict(afterReservation, conflictOffset + 1, throughReservation)
            }
        }
    }

    private fun verifyInvalidStartingPositions(
        admin: Admin,
        jdbc: JdbcTemplate,
        was: VerificationWas,
        retained: RetainedAfterConflict,
    ) {
        val position = retained.position
        assertTrue(retained.expireThrough > position.nextOffset)
        val deleted =
            admin
                .deleteRecords(mapOf(partition to RecordsToDelete.beforeOffset(retained.expireThrough)))
                .lowWatermarks()
                .getValue(partition)
                .get(timeout.toSeconds(), TimeUnit.SECONDS)
        assertEquals(retained.expireThrough, deleted.lowWatermark())
        IngestionLog().use { log ->
            was.start(log).use { restarted ->
                log.assertStopped(position.nextOffset, "오프셋이 보관 범위에 없습니다")
                assertEquals(position, readPosition(jdbc))
                assertLedger(restarted, retained.records, expectedAvailable = 800, expectedHold = 100)
            }
        }

        admin.deleteTopics(listOf(LEDGER_TOPIC)).all().get(timeout.toSeconds(), TimeUnit.SECONDS)
        val replacementId =
            admin
                .createTopics(listOf(NewTopic(LEDGER_TOPIC, 1, 1)))
                .topicId(LEDGER_TOPIC)
                .get(timeout.toSeconds(), TimeUnit.SECONDS)
                .toString()
        assertNotEquals(position.topicId, replacementId)
        awaitTopicId(admin, replacementId)
        IngestionLog().use { log ->
            was.start(log).use { restarted ->
                log.assertStopped(position.nextOffset, "출처가 저장된 위치와 다릅니다")
                assertEquals(position, readPosition(jdbc))
                assertLedger(restarted, retained.records, expectedAvailable = 800, expectedHold = 100)
            }
        }
    }

    private fun assertLedger(
        was: ConfigurableApplicationContext,
        records: List<ConsumerRecord<String, ByteArray>>,
        expectedAvailable: Long,
        expectedHold: Long,
    ) {
        val query = was.getBean(PostgresOrderQueryStore::class.java)
        val feed = was.getBean(PostgresOrderQueryFeedStore::class.java)
        val persisted =
            ProjectionInspection.ledgerPage(query, feed)
        val sequences = (1L..records.size.toLong()).toList()
        assertEquals(sequences, persisted.map { it.sequence })
        for ((record, batch) in records.zip(persisted)) {
            assertContentEquals(record.value(), FundsLedgerBatchCodec.encode(batch), "DB에 저장된 ${batch.sequence}번 분개와 Archive 위치")
        }
        val transactions = persisted.map { it.transactions.single() }
        assertEquals(expectedTransactions().take(records.size), transactions.map { it.transactionType to it.postings })
        val buyerPostings = transactions.flatMap { it.postings }

        fun accountBalance(account: String): Long =
            buyerPostings
                .filter { it.accountId == account }
                .sumOf { if (it.side == LedgerPostingSide.CREDIT) it.amount.value else -it.amount.value }
        assertEquals(expectedAvailable, accountBalance("USER:buyer:USDT:AVAILABLE"))
        assertEquals(expectedHold, accountBalance("USER:buyer:USDT:HOLD"))
    }

    private class VerificationWas(
        database: OrderQueryTestDatabase,
        private val directory: Path,
        private val nodes: TradingNodes,
        brokers: String,
    ) {
        private var nextInstance = 0
        private val shared =
            database.properties +
                mapOf(
                    "exchange.order-query.supported-markets" to market.value,
                    "exchange.order-query.source" to "live",
                    "exchange.order-query.archive-node-configs" to nodes.files.joinToString(","),
                    "exchange.ledger-ingestion.enabled" to "true",
                    "exchange.ledger-ingestion.bootstrap-servers" to brokers,
                    "exchange.ledger-ingestion.ledger-topic" to LEDGER_TOPIC,
                    "TRADING_GATEWAY_INGRESS_ENDPOINTS" to nodes.settings.fundsIngressEndpoints,
                    "server.port" to "0",
                    "server.address" to "127.0.0.1",
                    "server.tomcat.threads.max" to "8",
                    "server.tomcat.threads.min-spare" to "2",
                    "spring.main.banner-mode" to "off",
                    "logging.level.root" to "ERROR",
                    "logging.level.${KafkaFundsLedgerIngestionWorker::class.java.name}" to "INFO",
                )

        fun start(
            log: IngestionLog,
            pause: PauseAfterReleaseCommit? = null,
        ): ConfigurableApplicationContext {
            val instance = nextInstance++
            val settings =
                shared +
                    mapOf(
                        "TRADING_GATEWAY_RUN_ROOT" to directory.resolve("ingestion-gateway-$instance").toString(),
                        "TRADING_GATEWAY_EGRESS_ENDPOINT" to "127.0.0.1:${nodes.basePort + 32}",
                    )
            val args = settings.map { (key, value) -> "--$key=$value" }.toTypedArray()
            return SpringApplicationBuilder(ExchangeCoreApplication::class.java)
                .initializers({ context ->
                    log.attach()
                    if (pause != null) {
                        context.addBeanFactoryPostProcessor { factory ->
                            factory.addBeanPostProcessor(
                                object : BeanPostProcessor {
                                    override fun postProcessAfterInitialization(
                                        bean: Any,
                                        beanName: String,
                                    ): Any = if (bean is PlatformTransactionManager) pause.observe(bean) else bean
                                },
                            )
                        }
                    }
                })
                .run(*args)
        }
    }

    private class PauseAfterReleaseCommit(
        private val jdbc: JdbcTemplate,
    ) {
        private val armed = AtomicBoolean(false)
        private val releaseCommitted = CountDownLatch(1)
        private val workerInterrupted = CountDownLatch(1)

        fun arm() {
            armed.set(true)
        }

        fun awaitCommit() {
            assertTrue(releaseCommitted.await(timeout.toSeconds(), TimeUnit.SECONDS), "6번 PostgreSQL 커밋을 확인하지 못했다")
        }

        fun assertWorkerInterrupted() {
            assertEquals(0L, workerInterrupted.count, "WAS 종료가 커밋 응답을 기다리던 저장 작업을 깨워야 한다")
        }

        fun observe(manager: PlatformTransactionManager): PlatformTransactionManager =
            object : PlatformTransactionManager by manager {
                override fun commit(status: TransactionStatus) {
                    manager.commit(status)
                    if (!armed.get() || readPosition(jdbc)?.ledgerThrough != 6L || !armed.compareAndSet(true, false)) return
                    releaseCommitted.countDown()
                    try {
                        // DB는 커밋을 반환했지만 저장 작업이 결과를 받기 전에 중단한다.
                        CountDownLatch(1).await(60, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        workerInterrupted.countDown()
                        Thread.currentThread().interrupt()
                    }
                    throw TransactionSystemException("PostgreSQL 커밋 이후 저장 작업을 중단했습니다")
                }
            }
    }

    private class IngestionLog : AutoCloseable {
        private val logger = LoggerFactory.getLogger(KafkaFundsLedgerIngestionWorker::class.java) as Logger
        private val events = LinkedBlockingQueue<ILoggingEvent>()
        private val appender =
            object : AppenderBase<ILoggingEvent>() {
                override fun append(event: ILoggingEvent) {
                    if (event.level.isGreaterOrEqual(Level.INFO)) events.add(event)
                }
            }

        fun attach() {
            appender.start()
            logger.addAppender(appender)
        }

        fun assertSeek(offset: Long) {
            val event = nextEvent()
            assertTrue(event.formattedMessage.contains("Kafka 원장 저장을 시작합니다"), event.formattedMessage)
            assertEquals(listOf(sourceKey, offset), event.argumentArray.toList())
        }

        fun assertRetry(offset: Long) {
            val event = nextEvent(includeWarnings = true)
            assertEquals(Level.WARN, event.level)
            assertTrue(event.formattedMessage.contains("Kafka 원장 저장 위치를 다시 확인합니다"), event.formattedMessage)
            assertEquals(listOf(sourceKey, LEDGER_TOPIC, offset), event.argumentArray.toList())
            assertCause(event, "release position write rejected after ledger insert")
        }

        fun assertStopped(
            offset: Long,
            causeMessage: String,
        ) {
            val event = nextEvent()
            assertTrue(event.formattedMessage.contains("Kafka 원장 저장을 중단합니다"), event.formattedMessage)
            assertEquals(listOf(sourceKey, LEDGER_TOPIC, 0, offset), event.argumentArray.toList())
            assertCause(event, causeMessage)
        }

        private fun assertCause(
            event: ILoggingEvent,
            message: String,
        ) {
            val messages = generateSequence(event.throwableProxy) { it.cause }.mapNotNull { it.message }.toList()
            assertTrue(messages.any { it.contains(message) }, messages.toString())
        }

        private fun nextEvent(includeWarnings: Boolean = false): ILoggingEvent {
            val deadline = System.nanoTime() + timeout.toNanos()
            while (true) {
                val event =
                    assertNotNull(
                        events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS),
                        "Kafka 저장 작업의 시작, 재시도 또는 중단 로그가 없다",
                    )
                if (includeWarnings || event.level != Level.WARN) return event
            }
        }

        override fun close() {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    private data class StoredPosition(
        val source: ClusterLineage,
        val clusterId: String,
        val topic: String,
        val topicId: String,
        val partition: Int,
        val nextOffset: Long,
        val ledgerThrough: Long,
    ) {
        fun after(record: ConsumerRecord<String, ByteArray>): StoredPosition =
            copy(nextOffset = record.offset() + 1, ledgerThrough = sequence(record))
    }

    private data class RetainedAfterConflict(
        val position: StoredPosition,
        val expireThrough: Long,
        val records: List<ConsumerRecord<String, ByteArray>>,
    )

    private companion object {
        val partition = TopicPartition(LEDGER_TOPIC, 0)

        fun initialPosition(admin: Admin): StoredPosition =
            StoredPosition(
                source = lineage,
                clusterId = admin.describeCluster().clusterId().get(timeout.toSeconds(), TimeUnit.SECONDS),
                topic = LEDGER_TOPIC,
                topicId = topicId(admin),
                partition = partition.partition(),
                nextOffset = 0L,
                ledgerThrough = 0L,
            )

        fun readPosition(jdbc: JdbcTemplate): StoredPosition? =
            jdbc
                .query(
                    """
                    select funds_lineage_high, funds_lineage_low, kafka_cluster_id, topic_name, topic_id,
                           partition_id, next_offset, ledger_through
                    from order_query.kafka_funds_ledger_position where namespace = ?
                    """.trimIndent(),
                    { row, _ ->
                        StoredPosition(
                            source = ClusterLineage(row.getLong("funds_lineage_high"), row.getLong("funds_lineage_low")),
                            clusterId = row.getString("kafka_cluster_id"),
                            topic = row.getString("topic_name"),
                            topicId = row.getString("topic_id"),
                            partition = row.getInt("partition_id"),
                            nextOffset = row.getLong("next_offset"),
                            ledgerThrough = row.getLong("ledger_through"),
                        )
                    },
                    sourceKey,
                ).singleOrNull()

        fun awaitPosition(
            jdbc: JdbcTemplate,
            expected: StoredPosition,
        ) {
            val deadline = System.nanoTime() + timeout.toNanos()
            var current = readPosition(jdbc)
            while (current != expected && System.nanoTime() - deadline < 0) {
                Thread.sleep(10)
                current = readPosition(jdbc)
            }
            assertEquals(expected, current)
        }

        fun awaitTopicId(
            admin: Admin,
            expected: String,
        ) {
            val deadline = System.nanoTime() + timeout.toNanos()
            while (true) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Kafka 원장 토픽에서 새 ID $expected 을 확인하지 못했다" }
                try {
                    if (topicId(admin, remaining) == expected) return
                } catch (failure: ExecutionException) {
                    if (failure.cause !is UnknownTopicOrPartitionException) throw failure
                }
                Thread.sleep(25)
            }
        }

        fun topicId(
            admin: Admin,
            timeoutNanos: Long = timeout.toNanos(),
        ): String =
            admin
                .describeTopics(listOf(LEDGER_TOPIC))
                .topicNameValues()
                .getValue(LEDGER_TOPIC)
                .get(timeoutNanos, TimeUnit.NANOSECONDS)
                .topicId()
                .toString()

        fun ledgerRecords(
            brokers: String,
            through: Long,
        ): List<ConsumerRecord<String, ByteArray>> =
            readCommittedRecords(brokers, LEDGER_TOPIC) { payload -> FundsLedgerBatchCodec.decode(payload).sequence == through }

        fun sequence(record: ConsumerRecord<String, ByteArray>): Long = FundsLedgerBatchCodec.decode(record.value()).sequence

        fun appendCommitted(
            producer: Producer<String, ByteArray>,
            payload: ByteArray,
        ): Long {
            producer.beginTransaction()
            val offset = append(producer, payload)
            producer.commitTransaction()
            return offset
        }

        fun append(
            producer: Producer<String, ByteArray>,
            payload: ByteArray,
        ): Long {
            val record = ProducerRecord(LEDGER_TOPIC, partition.partition(), sourceKey, payload)
            return producer.send(record).get(timeout.toSeconds(), TimeUnit.SECONDS).offset()
        }
    }
}
