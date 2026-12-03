package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.application.port.LedgerPublicationFrame
import com.exchange.core.api.trading.application.port.LedgerPublicationPosition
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
import com.exchange.core.api.trading.infrastructure.aeron.KafkaFundsLedgerTestFixture.kafkaPublisher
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
import com.exchange.core.api.trading.infrastructure.codec.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.kafka.KafkaLedgerPublicationProducerFactory
import com.exchange.core.ledger.LedgerTransaction
import com.exchange.core.ledger.LedgerTransactionType
import com.exchange.core.order.Side
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.CancelIntent
import com.exchange.core.trading.ClusterLineage
import com.exchange.core.trading.FundsLedgerBatch
import com.exchange.core.trading.RequestToken
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.GroupState
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.InvalidProducerEpochException
import org.apache.kafka.common.errors.ProducerFencedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import java.net.http.HttpClient
import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KafkaFundsLedgerPublicationTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `1 MiB를 넘는 유효한 정산 분개 묶음을 Kafka에 커밋하고 같은 바이트로 읽는다`() {
        val settlementPostings = expectedTransactions().single { it.first == LedgerTransactionType.SETTLEMENT }.second
        val transactions =
            List(5_500) { index ->
                LedgerTransaction(
                    "settlement-$index",
                    "trade-executed-$index",
                    LedgerTransactionType.SETTLEMENT,
                    Instant.EPOCH,
                    settlementPostings,
                )
            }
        val batch = FundsLedgerBatch(lineage, sequence = 1, logPosition = 64, transactions = transactions)
        val payload = FundsLedgerBatchCodec.encode(batch)
        assertTrue(payload.size > 1024 * 1024 && batch.canonicalBytes <= FundsLedgerBatch.MAX_CANONICAL_BYTES)

        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            val producer = KafkaLedgerPublicationProducerFactory.open(brokers, "funds-ledger-$sourceKey")
            kafkaPublisher(lineage, brokers, producer, newTopics = true).use { publisher ->
                assertNull(publisher.resumePosition())
                val otherSource = FundsLedgerBatch(ClusterLineage(43, 44), batch.sequence, batch.logPosition, transactions)
                assertFailsWith<IllegalArgumentException> { publisher.publish(LedgerPublicationFrame(listOf(otherSource))) }
                publisher.publish(LedgerPublicationFrame(listOf(batch)))
            }
            val position = readCommitted(brokers, POSITION_TOPIC) { true }.single()
            assertEquals(LedgerPublicationPosition(64, 1), decodePosition(position))
            val committed = readCommitted(brokers, LEDGER_TOPIC) { true }
            assertContentEquals(payload, committed.single())
        }
    }

    @Test
    fun `Kafka에 확정된 반환 분개는 재시작 뒤 한 번만 남고 다음 예약을 발행한다`() {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            withTradingNodes(directory) { (fundsSettings, funds) ->
                prepareBalances(funds)
                val buyOrder = admit(funds, buyer, Side.BUY, quantity = 3, requestSequence = 1)
                admit(funds, seller, Side.SELL, quantity = 1, requestSequence = 1)
                val settlementPosition = awaitLedgerPosition(fundsSettings, 5)

                var interruptPublication = false
                val releaseSends = mutableListOf<Future<RecordMetadata>>()
                val producer = producer(brokers)
                val interruptedProducer =
                    object : Producer<String, ByteArray> by producer {
                        override fun send(record: ProducerRecord<String, ByteArray>): Future<RecordMetadata> {
                            val result = producer.send(record)
                            if (interruptPublication) releaseSends.add(result)
                            return result
                        }

                        override fun commitTransaction() {
                            if (!interruptPublication) {
                                producer.commitTransaction()
                                return
                            }

                            val sentTopics = releaseSends.map { it.get(timeout.toSeconds(), TimeUnit.SECONDS).topic() }
                            assertEquals(listOf(LEDGER_TOPIC, POSITION_TOPIC), sentTopics)
                            assertPublished(brokers, ledgerThrough = 5, logPosition = settlementPosition)
                            producer.commitTransaction()
                            throw PublicationInterrupted()
                        }
                    }

                val releasePosition =
                    publisher(fundsSettings, brokers, interruptedProducer, newTopics = true).use { publisher ->
                        assertNull(publisher.start())
                        val settled = LedgerPublicationPosition(settlementPosition, 5)
                        assertEquals(settled, publisher.publishThrough(settlementPosition))

                        val cancel = CancelIntent(market, buyOrder, 1)
                        val cancelCommand = SplitOrderDeliveryCommand.Cancel(RequestToken(buyer, 0, 1, 2), cancel)
                        assertEquals("ACCEPTED", funds.request(cancelCommand).code)
                        val position = awaitLedgerPosition(fundsSettings, 6)
                        interruptPublication = true
                        assertFailsWith<PublicationInterrupted> { publisher.publishThrough(position) }
                        position
                    }

                assertPublished(brokers, ledgerThrough = 6, logPosition = releasePosition)
                val restartArchive = archiveInTwoParts(fundsSettings, settlementPosition)
                publisher(fundsSettings, brokers, producer(brokers), source = restartArchive).use { restarted ->
                    assertEquals(LedgerPublicationPosition(releasePosition, 6), restarted.start())

                    admit(funds, buyer, Side.BUY, quantity = 1, requestSequence = 3)
                    val reservationPosition = awaitLedgerPosition(fundsSettings, 7)
                    assertEquals(LedgerPublicationPosition(reservationPosition, 7), restarted.publishThrough(reservationPosition))
                    assertPublished(brokers, ledgerThrough = 7, logPosition = reservationPosition)
                }
            }
        }
    }

    @Test
    fun `첫 발행이 커밋 전에 중단되면 새 발행자가 빈 이력의 첫 분개부터 이어 간다`() {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            withTradingNodes(directory) { (settings, funds) ->
                prepareBalances(funds)
                val opening = awaitLedgerPosition(settings, 2)
                val producer = producer(brokers)
                val interrupted =
                    object : Producer<String, ByteArray> by producer {
                        override fun commitTransaction() {
                            // 분개와 위치 전송 성공 뒤 커밋 요청을 보내기 전에 첫 발행자가 멈춘다.
                            throw PublicationInterrupted()
                        }
                    }
                publisher(settings, brokers, interrupted, newTopics = true).use { first ->
                    assertNull(first.start())
                    assertFailsWith<PublicationInterrupted> { first.publishThrough(opening) }
                }

                publisher(settings, brokers, producer(brokers), newTopics = true).use { restarted ->
                    assertNull(restarted.start())
                    assertEquals(LedgerPublicationPosition(opening, 2), restarted.publishThrough(opening))
                }
                assertPublished(brokers, ledgerThrough = 2, logPosition = opening)
            }
        }
    }

    @Test
    fun `발행 위치가 사라져도 이미 분개가 있는 Kafka 원장을 새 토픽으로 시작할 수 없다`() {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            withTradingNodes(directory) { (settings, funds) ->
                prepareBalances(funds)
                val opening = awaitLedgerPosition(settings, 2)
                publisher(settings, brokers, producer(brokers), newTopics = true).use { first ->
                    first.start()
                    first.publishThrough(opening)
                }
                assertPublished(brokers, ledgerThrough = 2, logPosition = opening)

                // 위치 토픽만 새것으로 교체한 운영 사고를 재현한다. 원장 토픽의 실제 분개는 그대로 있다.
                val blankPositionTopic = "$POSITION_TOPIC-empty"
                Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
                    admin.createTopics(listOf(NewTopic(blankPositionTopic, 1, 1))).all().get(timeout.toSeconds(), TimeUnit.SECONDS)
                }
                publisher(settings, brokers, producer(brokers), positionTopic = blankPositionTopic, newTopics = true).use { restarted ->
                    val failure = assertFailsWith<IllegalStateException> { restarted.start() }
                    assertTrue(failure.message.orEmpty().contains("확정 기록이 없는 새 토픽에서만"))
                }
                assertPublished(brokers, ledgerThrough = 2, logPosition = opening)

                // 조회 결과가 비어도 원장의 시작 오프셋이 사라졌다면 이력을 다시 보낼 수 없다.
                val partition = TopicPartition(LEDGER_TOPIC, 0)
                Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
                    val end = admin.listOffsets(mapOf(partition to OffsetSpec.latest())).partitionResult(partition)
                    val offset = end.get(timeout.toSeconds(), TimeUnit.SECONDS).offset()
                    val deletion = admin.deleteRecords(mapOf(partition to RecordsToDelete.beforeOffset(offset)))
                    val deleted = deletion.lowWatermarks().getValue(partition).get(timeout.toSeconds(), TimeUnit.SECONDS)
                    assertEquals(offset, deleted.lowWatermark())
                }
                publisher(settings, brokers, producer(brokers), positionTopic = blankPositionTopic, newTopics = true).use { restarted ->
                    assertFailsWith<IllegalStateException> { restarted.start() }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(LedgerCommitPause::class)
    fun `두 WAS 중 발행자가 반환 분개 커밋에서 멈추면 대기 WAS가 Kafka 위치부터 이어 간다`(timing: LedgerCommitPause) {
        kafkaContainer().use { kafka ->
            kafka.start()
            val brokers = kafka.bootstrapServers
            createTopics(brokers)
            OrderQueryTestDatabase().use { database ->
                withTradingNodes(directory) { nodes ->
                    val pause = LedgerPublicationPause(LEDGER_TOPIC, timing)
                    val was =
                        KafkaLedgerPublicationWas(
                            database = database,
                            directory = directory,
                            nodeFiles = nodes.files,
                            fundsIngress = nodes.settings.fundsIngressEndpoints,
                            firstEgressPort = nodes.basePort + 32,
                            brokers = brokers,
                            ledgerTopic = LEDGER_TOPIC,
                            positionTopic = POSITION_TOPIC,
                        )
                    was.start(instance = 0, factory = pause.factory(0)).use { first ->
                        was.start(instance = 1, factory = pause.factory(1)).use { second ->
                            try {
                                verifyHandover(brokers, nodes, listOf(first, second), pause, timing)
                            } finally {
                                pause.resume()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun verifyHandover(
        brokers: String,
        nodes: TradingNodes,
        servers: List<ServletWebServerApplicationContext>,
        pause: LedgerPublicationPause,
        timing: LedgerCommitPause,
    ) {
        awaitSingleAssignedPublisher(brokers)
        prepareBalances(nodes.funds)
        val buyOrder = admit(nodes.funds, buyer, Side.BUY, quantity = 3, requestSequence = 1)
        admit(nodes.funds, seller, Side.SELL, quantity = 1, requestSequence = 1)
        val settlement = awaitLedgerPosition(nodes.settings, 5)
        try {
            pause.settlementCommit.get(timeout.toSeconds(), TimeUnit.SECONDS)
        } catch (failure: TimeoutException) {
            throw AssertionError("Archive에 5번 정산이 있으나 Kafka 커밋을 확인하지 못했습니다. 확인한 커밋=${pause.commits}", failure)
        }
        assertPublished(brokers, ledgerThrough = 5, logPosition = settlement)
        val standby =
            HttpClient.newHttpClient().use { http ->
                val cancelBody = """{"userId":"buyer","channel":0,"epoch":1,"sequence":2,"expectedConfigurationVersion":1}"""
                http.postLedgerOrder(servers.first(), "/${buyOrder.value}/cancel", cancelBody)
                val paused = pause.pausedOwner.get(timeout.toSeconds(), TimeUnit.SECONDS)
                val standby = 1 - paused
                val release = awaitLedgerPosition(nodes.settings, 6)
                if (timing == LedgerCommitPause.BEFORE_COMMIT) {
                    assertPublished(brokers, ledgerThrough = 5, logPosition = settlement)
                } else {
                    assertPublished(brokers, ledgerThrough = 6, logPosition = release)
                }
                val reserveBody =
                    """{"userId":"buyer","channel":0,"epoch":1,"sequence":3,"expectedConfigurationVersion":1,"side":"BUY",""" +
                        """"orderType":"LIMIT","timeInForce":"GTC","price":100,"quantity":1}"""
                http.postLedgerOrder(servers[standby], "", reserveBody)
                standby
            }

        // 기존 발행자가 계속 멈춰 있어야 대기 WAS가 소유권을 받아 7번을 확정하는지 확인할 수 있다.
        assertEquals(standby, pause.subsequentCommit.get(75, TimeUnit.SECONDS))
        val reservation = awaitLedgerPosition(nodes.settings, 7)
        assertPublished(brokers, ledgerThrough = 7, logPosition = reservation)
        val inherited =
            pause.commits
                .filter { (instance, sequence) -> instance == standby && sequence > 5L }
                .map { it.second }
        val expected = if (timing == LedgerCommitPause.BEFORE_COMMIT) listOf(6L, 7L) else listOf(7L)
        assertEquals(expected, inherited, "인계받은 WAS가 실제로 커밋한 원장 순번")

        pause.resume()
        val lateFailure = pause.resumed.get(timeout.toSeconds(), TimeUnit.SECONDS)
        if (timing == LedgerCommitPause.BEFORE_COMMIT) {
            assertTrue(lateFailure is ProducerFencedException || lateFailure is InvalidProducerEpochException, "늦은 커밋 결과: $lateFailure")
        } else {
            assertNull(lateFailure, "이미 확정된 커밋 응답")
        }
        pause.oldProducerClosed.get(timeout.toSeconds(), TimeUnit.SECONDS)
        assertPublished(brokers, ledgerThrough = 7, logPosition = reservation)
    }

    private fun awaitSingleAssignedPublisher(brokers: String) {
        val group = "funds-ledger-owner-$sourceKey"
        val partition = TopicPartition(POSITION_TOPIC, 0)
        Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
            val deadline = System.nanoTime() + timeout.toNanos()
            do {
                val groups = admin.listConsumerGroups().all().get(timeout.toSeconds(), TimeUnit.SECONDS)
                if (groups.any { it.groupId() == group }) {
                    val descriptions = admin.describeConsumerGroups(listOf(group)).all().get(timeout.toSeconds(), TimeUnit.SECONDS)
                    val description = descriptions.getValue(group)
                    val assigned = description.members().map { it.assignment().topicPartitions() }
                    val hasOwnerAndStandby = assigned.size == 2 && setOf(partition) in assigned && emptySet<TopicPartition>() in assigned
                    if (description.groupState() == GroupState.STABLE && hasOwnerAndStandby) return
                }
                Thread.sleep(100)
            } while (System.nanoTime() < deadline)
            error("두 WAS가 합류해 하나만 발행 위치 파티션을 맡지 못했습니다")
        }
    }

    private fun archiveInTwoParts(
        settings: SplitTradingNodeSettings,
        firstEnd: Long,
    ): SplitArchiveSource {
        val archive = archive(settings)
        return object : SplitArchiveSource by archive {
            // 실제 Archive는 긴 재생 요청을 한 번에 다 읽지 않는다. 짧은 실제 기록에도 같은 경계를 만든다.
            override fun readThrough(
                afterPosition: Long,
                throughPosition: Long,
                consume: (RecordedApplicationFrame) -> Unit,
            ): SplitArchiveRead {
                val end = if (afterPosition < firstEnd) minOf(firstEnd, throughPosition) else throughPosition
                return archive.readThrough(afterPosition, end, consume)
            }
        }
    }

    private fun assertPublished(
        brokers: String,
        ledgerThrough: Long,
        logPosition: Long,
    ) {
        val ledgerRecords = readCommitted(brokers, LEDGER_TOPIC) { value -> FundsLedgerBatchCodec.decode(value).sequence >= ledgerThrough }
        val ledger = ledgerRecords.map(FundsLedgerBatchCodec::decode)
        assertEquals((1L..ledgerThrough).toList(), ledger.map { it.sequence }, "Kafka 원장 순번")
        assertEquals(List(ledger.size) { lineage }, ledger.map { it.lineage })
        val positionRecords = readCommitted(brokers, POSITION_TOPIC) { value -> decodePosition(value).ledgerSequence >= ledgerThrough }
        val positions = positionRecords.map(::decodePosition)
        assertEquals(LedgerPublicationPosition(logPosition, ledgerThrough), positions.lastOrNull(), "Kafka 발행 위치")
        assertTrue(positions.zipWithNext().all { (first, next) -> first.ledgerSequence < next.ledgerSequence })
        for (position in positions) {
            val batch = ledger.single { it.sequence == position.ledgerSequence }
            assertEquals(batch.logPosition, position.logPosition, "Kafka 체크포인트와 분개가 가리키는 Archive 위치")
        }
        assertEquals(logPosition, ledger.last().logPosition)

        val transactions = ledger.map { it.transactions.single() }
        val actual = transactions.map { it.transactionType to it.postings }
        assertEquals(expectedTransactions().take(ledgerThrough.toInt()), actual, "Kafka 원장 분개")
    }

    private fun decodePosition(value: ByteArray): LedgerPublicationPosition {
        assertEquals(2 * Long.SIZE_BYTES, value.size, "발행 위치 레코드 길이")
        val bytes = ByteBuffer.wrap(value)
        return LedgerPublicationPosition(bytes.long, bytes.long)
    }

    private fun readCommitted(
        brokers: String,
        topic: String,
        reachedExpected: (ByteArray) -> Boolean,
    ): List<ByteArray> = readCommittedRecords(brokers, topic, reachedExpected).map { it.value() }

    private class PublicationInterrupted : RuntimeException("실제 Kafka 커밋 뒤 발행 작업을 중단했습니다")
}
