package com.exchange.core.api.ledger.stream.infrastructure.kafka

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationMode
import com.exchange.core.api.ledger.stream.application.port.LedgerPublicationSource
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.LoggerFactory
import java.time.Duration

/** 위치 토픽의 0번 파티션을 맡은 WAS만 자금 Archive와 트랜잭션 생산자를 연다. */
class KafkaFundsLedgerPublicationWorker(
    private val bootstrapServers: String,
    private val ledgerTopic: String,
    private val positionTopic: String,
    private val source: LedgerPublicationSource,
    private val newTopics: Boolean = false,
    private val producerFactory: KafkaLedgerProducerFactory = KafkaLedgerPublicationProducerFactory,
    private val frameEncoder: KafkaLedgerFrameEncoder? = null,
    ownershipNamespace: String? = null,
    private val preencodedRecord: KafkaPreencodedLedgerRecord? = null,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val positionPartition = TopicPartition(positionTopic, 0)
    private val sourceKey = "${source.lineage.high}:${source.lineage.low}"
    private val ownershipKey = if (ownershipNamespace == null) sourceKey else "$ownershipNamespace-$sourceKey"

    init {
        require(ownershipNamespace == null || (newTopics && ownershipNamespace.isNotBlank()))
        require(frameEncoder == null || ownershipNamespace != null)
        require((source.mode == LedgerPublicationMode.PREENCODED) == (preencodedRecord != null))
        require(preencodedRecord == null || frameEncoder != null)
        require(source.mode == LedgerPublicationMode.STANDARD || ownershipNamespace != null)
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

    /** 커밋 결과가 불확실하거나 소유권을 잃으면 다음 그룹 할당부터 새로 시작한다. */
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
                logger.warn("Kafka 원장 발행 그룹에 다시 참가합니다. 출처={}", sourceKey, failure)
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    /** 그룹은 발행자만 정한다. 인계받은 발행자는 확정된 위치를 Kafka에서 다시 읽는다. */
    private fun serveGroup(group: KafkaConsumer<String, ByteArray>) {
        var assignment = 0L
        group.subscribe(
            listOf(positionTopic),
            object : ConsumerRebalanceListener {
                override fun onPartitionsRevoked(partitions: Collection<TopicPartition>) {
                    if (positionPartition in partitions) assignment++
                }

                override fun onPartitionsAssigned(partitions: Collection<TopicPartition>) {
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
        source.open().use { input ->
            consumer(ownerGroup = false).use { reader ->
                val producer = producerFactory.open(bootstrapServers, "funds-ledger-$ownershipKey")
                try {
                    val publisher =
                        KafkaFundsLedgerPublisher(
                            sourceLineage = source.lineage,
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
                    input.withReplay(publisher) { publication ->
                        val saved = publication.start()
                        logger.info("Kafka 원장 발행을 시작합니다. 출처={}, 확정 위치={}", sourceKey, saved)
                        while (!closed) {
                            if (!publication.publishNext()) group.poll(GROUP_POLL)
                        }
                    }
                } finally {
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
