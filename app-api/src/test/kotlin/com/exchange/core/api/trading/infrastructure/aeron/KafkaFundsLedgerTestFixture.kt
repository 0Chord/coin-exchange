package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaFundsLedgerPublisher
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerFrameEncoder
import com.exchange.core.api.trading.infrastructure.aeron.archive.AeronSplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveMember
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentSplitTradingNode
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveFundsLedgerPublication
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
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.TopicConfig
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

internal object KafkaFundsLedgerTestFixture {
    const val LEDGER_TOPIC = "funds-ledger-test"
    const val POSITION_TOPIC = "funds-ledger-position-test"
    val timeout: Duration = Duration.ofSeconds(20)

    val lineage = ClusterLineage(41, 42)
    val sourceKey = "${lineage.high}:${lineage.low}"
    val market = MarketId("BTC-USDT")
    val buyer = UserId("buyer")
    val seller = UserId("seller")
    private val quote = AssetId("USDT")

    fun kafkaContainer() =
        KafkaContainer(DockerImageName.parse("apache/kafka:4.2.0"))
            .withEnv("KAFKA_HEAP_OPTS", "-Xms128m -Xmx256m")
            .withEnv("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1")
            .withEnv("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1")
            .withEnv("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1")

    data class TradingNodes(
        val settings: SplitTradingNodeSettings,
        val funds: SplitOrderDeliveryClient,
        val files: List<Path>,
        val basePort: Int,
    ) {
        fun openFundsClient(): SplitOrderDeliveryClient = SplitOrderDeliveryClient(endpoint(settings, matching = false), 10_000)
    }

    fun withTradingNodes(
        directory: Path,
        verify: (TradingNodes) -> Unit,
    ) {
        val testSettings = SplitTradingHttpTestSettings(directory, lineage)
        val feeRates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)
        val manifest = testSettings.manifest(feeRates, maxFundingAccounts = 8)
        val manifestPath = directory.resolve("manifest.bin")
        Files.write(manifestPath, BoundedTradingStateCodec().encodeManifest(manifest))
        val basePort = testSettings.availablePorts()
        val fundsEnvironment = testSettings.settingsEnvironment(manifestPath, TradingServiceRole.FUNDS, basePort, archiveQuery = true)
        val matchingEnvironment = testSettings.settingsEnvironment(manifestPath, TradingServiceRole.MATCHING, basePort, archiveQuery = true)
        val fundsSettings = SplitClusterSettings(fundsEnvironment).node()
        val matchingSettings = SplitClusterSettings(matchingEnvironment).node()

        val nodeFiles =
            listOf(
                writeNodeSettings(directory, fundsEnvironment, fundsSettings),
                writeNodeSettings(directory, matchingEnvironment, matchingSettings),
            )

        DevelopmentSplitTradingNode.start(fundsSettings).use { fundsNode ->
            DevelopmentSplitTradingNode.start(matchingSettings).use { matchingNode ->
                val initialize = SplitOrderDeliveryCommand.InitializeRole(fundsSettings.configuration.topologySha256)
                SplitOrderDeliveryClient(endpoint(matchingSettings, matching = true), 10_000).use { matching ->
                    assertEquals("INITIALIZED", matching.request(initialize).code)
                }
                SplitOrderDeliveryClient(endpoint(fundsSettings, matching = false), 10_000).use { funds ->
                    assertEquals("INITIALIZED", funds.request(initialize).code)
                    verify(TradingNodes(fundsSettings, funds, nodeFiles, basePort))
                }
                assertNull(fundsNode.error)
                assertNull(matchingNode.error)
            }
        }
    }

    fun writeNodeSettings(
        directory: Path,
        environment: Map<String, String>,
        settings: SplitTradingNodeSettings,
    ): Path {
        val transport = settings.transport
        val values =
            environment +
                mapOf(
                    "SPLIT_FUNDS_INGRESS" to settings.fundsIngressEndpoints,
                    "SPLIT_MATCHING_INGRESS" to settings.matchingIngressEndpoints,
                    "FUNDING_RUN_ROOT" to transport.runRoot.toString(),
                    "FUNDING_BASE_PORT" to transport.basePort.toString(),
                    "FUNDING_MEMBER_ID" to transport.memberId.toString(),
                    "FUNDING_MEMBERS" to transport.members,
                )
        val file = directory.resolve("${settings.role.name}-${transport.memberId}.properties")
        Files.newOutputStream(file).use { output -> Properties().apply { putAll(values) }.store(output, null) }
        return file
    }

    private fun endpoint(
        settings: SplitTradingNodeSettings,
        matching: Boolean,
    ): SplitOrderDeliveryEndpoint = settings.endpoint(matching).copy(egressEndpoint = "127.0.0.1:0")

    fun prepareBalances(funds: SplitOrderDeliveryClient) {
        val balances =
            listOf(
                OpeningBalance("buyer-opening", buyer, quote, Amount(1_000)),
                OpeningBalance("seller-opening", seller, AssetId("BTC"), Amount(3)),
            )
        for (balance in balances) {
            val funding = DevelopmentBalanceCommandPayload(balance, balance.preparationId, Instant.EPOCH)
            val prepare = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(funding))
            assertEquals("PREPARED", funds.request(prepare).code)
        }
        for (user in listOf(buyer, seller)) {
            val rotate = SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0))
            assertEquals("ISSUED", funds.request(rotate).code)
        }
    }

    fun admit(
        funds: SplitOrderDeliveryClient,
        user: UserId,
        side: Side,
        quantity: Long,
        requestSequence: Long,
    ): OrderId {
        val intent = OrderIntent(market, 1, side, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(quantity))
        val command = BoundedTradingCommand.Admit(RequestToken(user, 0, 1, requestSequence), intent)
        val reply = funds.request(SplitOrderDeliveryCommand.Control(command))
        assertEquals("ACCEPTED", reply.code)
        return assertNotNull(reply.control?.admission?.orderId)
    }

    fun awaitLedgerPosition(
        settings: SplitTradingNodeSettings,
        sequence: Long,
    ): Long = awaitLedgerBatch(settings, sequence).logPosition

    fun awaitLedgerBatch(
        settings: SplitTradingNodeSettings,
        sequence: Long,
    ): FundsLedgerBatch {
        val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, settings.configuration)
        return archive(settings).use { source ->
            var readPosition = 0L
            var batch: FundsLedgerBatch? = null
            val deadline = System.nanoTime() + timeout.toNanos()
            while (batch == null && System.nanoTime() - deadline < 0) {
                val read =
                    source.read(readPosition) { frame ->
                        val facts = projection.apply(frame)
                        facts.ledger.firstOrNull { it.sequence == sequence }?.let { batch = it }
                    }
                if (read.position == readPosition) Thread.sleep(10)
                readPosition = read.position
            }
            assertNotNull(batch, "원장 ${sequence}번의 Archive 기록, 마지막으로 읽은 위치: $readPosition")
        }
    }

    fun archive(settings: SplitTradingNodeSettings): AeronSplitArchiveSource {
        val transport = settings.transport
        val member = SplitArchiveMember(transport.memberId, transport.driverDirectory, transport.clusterDirectory)
        return AeronSplitArchiveSource(listOf(member), settings.clusterId, settings.configuration.resultTopologySha256)
    }

    fun publisher(
        settings: SplitTradingNodeSettings,
        brokers: String,
        producer: Producer<String, ByteArray>,
        source: SplitArchiveSource = archive(settings),
        positionTopic: String = POSITION_TOPIC,
        newTopics: Boolean = false,
        ledgerOnlyReplay: Boolean = false,
    ): ArchiveFundsLedgerPublication {
        val publisher = kafkaPublisher(settings.configuration.fundsLineage, brokers, producer, positionTopic, newTopics)
        return ArchiveFundsLedgerPublication(source, settings.configuration, publisher, ledgerOnlyReplay = ledgerOnlyReplay)
    }

    fun kafkaPublisher(
        sourceLineage: ClusterLineage,
        brokers: String,
        producer: Producer<String, ByteArray>,
        positionTopic: String = POSITION_TOPIC,
        newTopics: Boolean = false,
        ledgerTopic: String = LEDGER_TOPIC,
        frameEncoder: KafkaLedgerFrameEncoder? = null,
    ): KafkaFundsLedgerPublisher =
        KafkaFundsLedgerPublisher(
            sourceLineage = sourceLineage,
            producer = producer,
            positionReader = consumer(brokers, "read_committed"),
            readEndOffsets = { partitions -> consumer(brokers, "read_uncommitted").use { it.endOffsets(partitions, timeout) } },
            ledgerTopic = ledgerTopic,
            positionTopic = positionTopic,
            newTopics = newTopics,
            frameEncoder = frameEncoder,
        )

    fun createTopics(
        brokers: String,
        replicas: Short = 1,
        minInSyncReplicas: Int = 1,
        ledgerTopic: String = LEDGER_TOPIC,
        positionTopic: String = POSITION_TOPIC,
    ) {
        val topicDefinitions =
            listOf(
                NewTopic(ledgerTopic, 1, replicas).configs(
                    mapOf(
                        TopicConfig.CLEANUP_POLICY_CONFIG to TopicConfig.CLEANUP_POLICY_DELETE,
                        TopicConfig.MAX_MESSAGE_BYTES_CONFIG to (3 * 1024 * 1024).toString(),
                        TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG to minInSyncReplicas.toString(),
                    ),
                ),
                NewTopic(positionTopic, 1, replicas).configs(
                    mapOf(
                        TopicConfig.CLEANUP_POLICY_CONFIG to TopicConfig.CLEANUP_POLICY_COMPACT,
                        TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG to minInSyncReplicas.toString(),
                    ),
                ),
            )

        Admin.create(mapOf(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
            admin.createTopics(topicDefinitions).all().get(timeout.toSeconds(), TimeUnit.SECONDS)
        }
    }

    fun producer(
        brokers: String,
        transactionalId: String = "funds-ledger-$sourceKey",
    ): KafkaProducer<String, ByteArray> =
        KafkaProducer(
            mapOf(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to brokers,
                ProducerConfig.TRANSACTIONAL_ID_CONFIG to transactionalId,
                ProducerConfig.ACKS_CONFIG to "all",
            ),
            StringSerializer(),
            ByteArraySerializer(),
        )

    private fun consumer(
        brokers: String,
        isolation: String,
    ): KafkaConsumer<String, ByteArray> =
        KafkaConsumer(
            mapOf(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to brokers,
                ConsumerConfig.ISOLATION_LEVEL_CONFIG to isolation,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
            ),
            StringDeserializer(),
            ByteArrayDeserializer(),
        )

    fun expectedTransactions(): List<Pair<LedgerTransactionType, List<LedgerPosting>>> {
        val btc = AssetId("BTC")
        val debit = LedgerPostingSide.DEBIT
        val credit = LedgerPostingSide.CREDIT
        return listOf(
            LedgerTransactionType.OPENING to
                listOf(
                    LedgerPosting("SYSTEM:USDT:DEVELOPMENT_FUNDING", quote, debit, Amount(1_000)),
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", quote, credit, Amount(1_000)),
                ),
            LedgerTransactionType.OPENING to
                listOf(
                    LedgerPosting("SYSTEM:BTC:DEVELOPMENT_FUNDING", btc, debit, Amount(3)),
                    LedgerPosting("USER:seller:BTC:AVAILABLE", btc, credit, Amount(3)),
                ),
            LedgerTransactionType.RESERVE to
                listOf(
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", quote, debit, Amount(300)),
                    LedgerPosting("USER:buyer:USDT:HOLD", quote, credit, Amount(300)),
                ),
            LedgerTransactionType.RESERVE to
                listOf(
                    LedgerPosting("USER:seller:BTC:AVAILABLE", btc, debit, Amount(1)),
                    LedgerPosting("USER:seller:BTC:HOLD", btc, credit, Amount(1)),
                ),
            LedgerTransactionType.SETTLEMENT to
                listOf(
                    LedgerPosting("USER:buyer:USDT:HOLD", quote, debit, Amount(100)),
                    LedgerPosting("USER:buyer:BTC:AVAILABLE", btc, credit, Amount(1)),
                    LedgerPosting("USER:seller:BTC:HOLD", btc, debit, Amount(1)),
                    LedgerPosting("USER:seller:USDT:AVAILABLE", quote, credit, Amount(100)),
                ),
            LedgerTransactionType.RELEASE to
                listOf(
                    LedgerPosting("USER:buyer:USDT:HOLD", quote, debit, Amount(200)),
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", quote, credit, Amount(200)),
                ),
            LedgerTransactionType.RESERVE to
                listOf(
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", quote, debit, Amount(100)),
                    LedgerPosting("USER:buyer:USDT:HOLD", quote, credit, Amount(100)),
                ),
        )
    }

    fun readCommittedRecords(
        brokers: String,
        topic: String,
        reachedExpected: (ByteArray) -> Boolean,
    ): List<ConsumerRecord<String, ByteArray>> =
        consumer(brokers, "read_committed").use { consumer ->
            val partition = TopicPartition(topic, 0)
            consumer.assign(listOf(partition))
            consumer.seekToBeginning(listOf(partition))
            val deadline = System.nanoTime() + timeout.toNanos()
            val records = mutableListOf<ConsumerRecord<String, ByteArray>>()
            while (System.nanoTime() - deadline < 0) {
                val end = consumer.endOffsets(listOf(partition), timeout).getValue(partition)
                while (consumer.position(partition, timeout) < end) {
                    check(System.nanoTime() - deadline < 0) { "Kafka $topic 커밋 끝 위치 $end 도달 시간 초과" }
                    for (record in consumer.poll(Duration.ofMillis(100))) {
                        assertEquals(sourceKey, record.key(), "$topic 기록 출처")
                        records.add(record)
                    }
                }
                val latest = records.lastOrNull()
                if (latest != null && reachedExpected(latest.value())) return records
                Thread.sleep(10)
            }
            error("Kafka $topic 에서 기대한 커밋 레코드를 찾지 못했습니다. 수신 건수=${records.size}")
        }
}
