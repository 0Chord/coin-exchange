package com.exchange.core.api.trading.infrastructure.kafka

import com.exchange.core.api.trading.infrastructure.aeron.ArchiveFundsLedgerPublication
import com.exchange.core.api.trading.infrastructure.aeron.PreencodedArchiveLedger
import com.exchange.core.api.trading.infrastructure.aeron.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.SplitTradingConfiguration
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.Executors

internal fun interface KafkaLedgerProducerFactory {
    fun open(
        bootstrapServers: String,
        transactionalId: String,
    ): Producer<String, ByteArray>
}

internal object KafkaLedgerPublicationProducerFactory : KafkaLedgerProducerFactory {
    override fun open(
        bootstrapServers: String,
        transactionalId: String,
    ): Producer<String, ByteArray> =
        KafkaProducer(
            mapOf(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
                ProducerConfig.TRANSACTIONAL_ID_CONFIG to transactionalId,
                ProducerConfig.ACKS_CONFIG to "all",
                ProducerConfig.BATCH_SIZE_CONFIG to 128 * 1024,
                ProducerConfig.COMPRESSION_TYPE_CONFIG to "lz4",
                // 원장이 허용하는 분개 묶음과 Kafka 키·레코드 헤더가 한 요청에 들어가야 한다.
                ProducerConfig.MAX_REQUEST_SIZE_CONFIG to (FundsLedgerBatch.MAX_CANONICAL_BYTES + 64 * 1024).toInt(),
                ProducerConfig.MAX_BLOCK_MS_CONFIG to 5_000,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to 5_000,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to 10_000,
            ),
            StringSerializer(),
            ByteArraySerializer(),
        )
}

/** 위치 토픽의 0번 파티션을 맡은 WAS만 자금 Archive와 트랜잭션 생산자를 연다. */
internal class KafkaFundsLedgerPublicationWorker(
    private val bootstrapServers: String,
    private val ledgerTopic: String,
    private val positionTopic: String,
    private val configuration: SplitTradingConfiguration,
    private val openSource: () -> SplitArchiveSource,
    private val newTopics: Boolean = false,
    private val producerFactory: KafkaLedgerProducerFactory = KafkaLedgerPublicationProducerFactory,
    private val frameEncoder: KafkaLedgerFrameEncoder? = null,
    ownershipNamespace: String? = null,
    private val ledgerOnlyReplay: Boolean = true,
    private val maxTransactionSequences: Int = ArchiveFundsLedgerPublication.DEFAULT_TRANSACTION_SEQUENCES,
    private val openPreencoded: (() -> PreencodedArchiveLedger?)? = null,
    private val preencodedRecord: KafkaPreencodedLedgerRecord? = null,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val positionPartition = TopicPartition(positionTopic, 0)
    private val sourceKey = "${configuration.fundsLineage.high}:${configuration.fundsLineage.low}"
    private val ownershipKey = if (ownershipNamespace == null) sourceKey else "$ownershipNamespace-$sourceKey"

    init {
        require(ownershipNamespace == null || (newTopics && ownershipNamespace.isNotBlank()))
        require(frameEncoder == null || ownershipNamespace != null)
        require((openPreencoded == null) == (preencodedRecord == null))
        require(openPreencoded == null || (ownershipNamespace != null && frameEncoder != null && ledgerOnlyReplay))
        require(maxTransactionSequences == ArchiveFundsLedgerPublication.DEFAULT_TRANSACTION_SEQUENCES || ownershipNamespace != null)
    }

    private val thread = Thread(::run, "kafka-funds-ledger").apply { isDaemon = true }

    @Volatile
    private var closed = false

    @Volatile
    private var groupConsumer: KafkaConsumer<String, ByteArray>? = null

    fun start() {
        check(!closed)
        thread.start()
    }

    private fun run() {
        while (!closed) {
            try {
                val group = consumer(ownerGroup = true)
                groupConsumer = group
                try {
                    serveGroup(group)
                } finally {
                    groupConsumer = null
                    if (closed) Thread.interrupted()
                    group.close(CloseOptions.timeout(Duration.ofSeconds(2)))
                }
            } catch (failure: Exception) {
                if (closed) return
                // 불확실한 커밋과 펜싱 모두 같은 세대에서 재시도하지 않는다. 새 그룹 할당이 있어야 다시 연다.
                logger.warn("Kafka 원장 발행 그룹에 다시 참가합니다. 출처={}", sourceKey, failure)
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun serveGroup(group: KafkaConsumer<String, ByteArray>) {
        var assignment = 0L
        group.subscribe(
            listOf(positionTopic),
            object : ConsumerRebalanceListener {
                override fun onPartitionsRevoked(partitions: Collection<TopicPartition>) {
                    // onPartitionsLost도 이 콜백으로 귀결된다. 이전 할당의 투영 상태는 다시 쓸 수 없다.
                    if (positionPartition in partitions) assignment++
                }

                override fun onPartitionsAssigned(partitions: Collection<TopicPartition>) {
                    // 그룹은 소유권만 정한다. 위치 값은 별도 read_committed 소비자로 처음부터 확인한다.
                    group.pause(partitions)
                }
            },
        )
        while (!closed) {
            group.poll(GROUP_POLL)
            if (positionPartition !in group.assignment()) continue
            val acquired = assignment

            fun checkOwnership(): ConsumerGroupMetadata {
                check(!closed) { "Kafka 원장 발행이 종료되었습니다" }
                group.poll(Duration.ZERO)
                val member = group.groupMetadata()
                val activeMember = member.generationId() >= 0 && member.memberId().isNotEmpty()
                check(assignment == acquired && positionPartition in group.assignment() && activeMember) {
                    "Kafka 원장 발행 파티션 소유권이 바뀌었습니다"
                }
                return member
            }
            publishWhileAssigned(group, ::checkOwnership)
        }
    }

    private fun publishWhileAssigned(
        group: KafkaConsumer<String, ByteArray>,
        checkOwnership: () -> ConsumerGroupMetadata,
    ) {
        checkOwnership()
        openSource().use { source ->
            consumer(ownerGroup = false).use { reader ->
                val producer = producerFactory.open(bootstrapServers, "funds-ledger-$ownershipKey")
                try {
                    val publisher =
                        KafkaFundsLedgerPublisher(
                            sourceLineage = configuration.fundsLineage,
                            producer = producer,
                            positionReader = reader,
                            ledgerTopic = ledgerTopic,
                            positionTopic = positionTopic,
                            readEndOffsets = { partitions -> group.endOffsets(partitions, METADATA_TIMEOUT) },
                            newTopics = newTopics,
                            checkOwnership = checkOwnership,
                            frameEncoder = frameEncoder,
                            preencodedRecord = preencodedRecord,
                        )
                    // 다음 Archive 범위 하나만 먼저 읽는다. Kafka 그룹 확인과 커밋은 기존 스레드가 맡는다.
                    val prefetch = Executors.newSingleThreadExecutor { action -> Thread(action, "kafka-ledger-archive") }
                    var cache: PreencodedArchiveLedger? = null
                    try {
                        cache = openPreencoded?.invoke()
                        val publication =
                            ArchiveFundsLedgerPublication(
                                source,
                                configuration,
                                publisher,
                                prefetchExecutor = prefetch,
                                ledgerOnlyReplay = ledgerOnlyReplay,
                                maxTransactionSequences = maxTransactionSequences,
                                preencoded = cache,
                                publishPreencoded =
                                    cache?.let { active ->
                                        { frames -> publisher.publishPreencoded(frames, active::checkUsable) }
                                    },
                            ) {
                                checkOwnership()
                            }
                        val saved = publication.start()
                        logger.info("Kafka 원장 발행을 시작합니다. 출처={}, 확정 위치={}", sourceKey, saved)
                        while (!closed) {
                            if (!publication.publishNext()) group.poll(GROUP_POLL)
                        }
                    } finally {
                        try {
                            prefetch.shutdownNow()
                            prefetch.close()
                        } finally {
                            cache?.close()
                        }
                    }
                } finally {
                    // 미확정 트랜잭션은 같은 ID의 다음 담당자가 initTransactions에서 정리한다.
                    if (closed) Thread.interrupted()
                    producer.close(Duration.ZERO)
                }
            }
        }
    }

    private fun consumer(ownerGroup: Boolean): KafkaConsumer<String, ByteArray> {
        val settings =
            mutableMapOf<String, Any>(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
                ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
                ConsumerConfig.ISOLATION_LEVEL_CONFIG to if (ownerGroup) "read_uncommitted" else "read_committed",
            )
        if (ownerGroup) {
            settings[ConsumerConfig.GROUP_ID_CONFIG] = "funds-ledger-owner-$ownershipKey"
            settings[ConsumerConfig.GROUP_PROTOCOL_CONFIG] = "classic"
            settings[ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG] = CooperativeStickyAssignor::class.java.name
            settings[ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG] = 10_000
            settings[ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG] = 30_000
        }
        return KafkaConsumer(settings, StringDeserializer(), ByteArrayDeserializer())
    }

    override fun close() {
        closed = true
        groupConsumer?.wakeup()
        thread.join(10_000)
        if (thread.isAlive) {
            thread.interrupt()
            thread.join(10_000)
        }
        check(!thread.isAlive) { "Kafka 원장 발행 작업을 종료하지 못했습니다" }
    }

    private companion object {
        val GROUP_POLL: Duration = Duration.ofMillis(100)
        val METADATA_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}
