package com.exchange.core.api.trading.infrastructure.kafka

import com.exchange.core.api.trading.application.port.FundsLedgerIngestionStore
import com.exchange.core.api.trading.application.port.LedgerIngestionPosition
import com.exchange.core.api.trading.application.port.LedgerIngestionPositionChangedException
import com.exchange.core.api.trading.application.port.LedgerIngestionSource
import com.exchange.core.api.trading.application.port.LedgerIngestionStoreUnavailableException
import com.exchange.core.api.trading.infrastructure.codec.FundsLedgerBatchCodec
import com.exchange.core.trading.ClusterLineage
import com.exchange.core.trading.FundsLedgerBatch
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.ListOffsetsOptions
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.IsolationLevel
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.Uuid
import org.apache.kafka.common.errors.RetriableException
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ExecutionException

/** Kafka의 확정 분개를 PostgreSQL에 저장하고, PostgreSQL에 함께 커밋된 위치에서 이어 읽는다. */
internal class KafkaFundsLedgerIngestionWorker(
    private val bootstrapServers: String,
    private val ledgerTopic: String,
    private val fundsLineage: ClusterLineage,
    private val store: FundsLedgerIngestionStore,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val sourceKey = "${fundsLineage.high}:${fundsLineage.low}"
    private val partition = TopicPartition(ledgerTopic, 0)
    private val thread = Thread(::run, "kafka-funds-ledger-ingestion").apply { isDaemon = true }

    @Volatile
    private var closed = false

    @Volatile
    private var activeConsumer: KafkaConsumer<String, ByteArray>? = null

    fun start() {
        check(!closed)
        thread.start()
    }

    private fun run() {
        while (!closed) {
            var offset: Long? = null
            try {
                var position = store.readPosition()
                val nextOffset = position?.nextOffset ?: 0L
                offset = nextOffset
                val source = validateKafkaStart(position, nextOffset)

                val consumer = openConsumer()
                activeConsumer = consumer
                try {
                    if (closed) return
                    consumer.assign(listOf(partition))
                    consumer.seek(partition, nextOffset)
                    logger.info("Kafka 원장 저장을 시작합니다. 출처={}, 다음 오프셋={}", sourceKey, nextOffset)

                    while (!closed) {
                        val records = consumer.poll(POLL_TIMEOUT)
                        for (record in records) {
                            if (closed) return
                            val recordOffset = record.offset()
                            offset = recordOffset
                            val batch = decodeRecord(record)
                            position = store.append(expected = position, source = source, offset = recordOffset, batch = batch)
                            offset = position.nextOffset
                        }
                    }
                } finally {
                    activeConsumer = null
                    if (closed) Thread.interrupted()
                    consumer.close(CloseOptions.timeout(Duration.ofSeconds(2)))
                }
            } catch (failure: Exception) {
                if (closed) return
                when (failure) {
                    is RetriableException,
                    is LedgerIngestionPositionChangedException,
                    is LedgerIngestionStoreUnavailableException,
                    -> {
                        logger.warn("Kafka 원장 저장 위치를 다시 확인합니다. 출처={}, 토픽={}, 오프셋={}", sourceKey, ledgerTopic, offset, failure)
                    }

                    else -> {
                        logger.error(
                            "Kafka 원장 저장을 중단합니다. 출처={}, 토픽={}, 파티션={}, 오프셋={}",
                            sourceKey,
                            ledgerTopic,
                            partition.partition(),
                            offset,
                            failure,
                        )
                        return
                    }
                }
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun validateKafkaStart(
        saved: LedgerIngestionPosition?,
        nextOffset: Long,
    ): LedgerIngestionSource {
        val settings =
            mapOf(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG to METADATA_TIMEOUT_MS,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG to METADATA_TIMEOUT_MS,
            )
        val admin = Admin.create(settings)
        try {
            val clusterId = admin.describeCluster().clusterId().await()
            check(!clusterId.isNullOrBlank()) { "Kafka 클러스터 ID를 확인할 수 없습니다" }
            val descriptions = admin.describeTopics(listOf(ledgerTopic))
            val topic = descriptions.topicNameValues().getValue(ledgerTopic).await()
            check(topic.partitions().map { it.partition() } == listOf(partition.partition())) {
                "Kafka 원장 토픽에는 0번 파티션 하나가 필요합니다"
            }
            val topicId = topic.topicId()
            check(topicId != null && topicId != Uuid.ZERO_UUID) { "Kafka 원장 토픽 ID를 확인할 수 없습니다" }
            val source =
                LedgerIngestionSource(
                    clusterId = clusterId,
                    topic = topic.name(),
                    topicId = topicId.toString(),
                    partition = partition.partition(),
                )
            check(saved == null || saved.source == source) {
                "Kafka 원장 출처가 저장된 위치와 다릅니다. 저장 출처=${saved?.source}, 확인된 출처=$source"
            }

            val earliest = readOffset(admin, OffsetSpec.earliest())
            // 열린 트랜잭션에 가려진 위치도 로그에 있으므로, 재개 위치는 high watermark까지 허용한다.
            val highWatermark = readOffset(admin, OffsetSpec.latest())
            check(nextOffset in earliest..highWatermark) {
                "Kafka 원장 오프셋이 보관 범위에 없습니다. 오프셋=$nextOffset, 보관 범위=$earliest..$highWatermark"
            }
            return source
        } finally {
            admin.close(Duration.ZERO)
        }
    }

    private fun readOffset(
        admin: Admin,
        spec: OffsetSpec,
    ): Long {
        val options = ListOffsetsOptions(IsolationLevel.READ_UNCOMMITTED)
        val result = admin.listOffsets(mapOf(partition to spec), options)
        return result.partitionResult(partition).await().offset()
    }

    private fun <T> KafkaFuture<T>.await(): T =
        try {
            get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }

    private fun decodeRecord(record: ConsumerRecord<String, ByteArray>): FundsLedgerBatch {
        check(record.key() == sourceKey) { "Kafka 원장 키의 자금 출처가 다릅니다. 키=${record.key()}" }
        val payload = checkNotNull(record.value()) { "Kafka 원장 레코드 본문이 비어 있습니다" }
        val batch = FundsLedgerBatchCodec.decode(payload)
        check(batch.lineage == fundsLineage) { "Kafka 원장 본문의 자금 출처가 다릅니다. 출처=${batch.lineage}" }
        return batch
    }

    private fun openConsumer(): KafkaConsumer<String, ByteArray> {
        val settings =
            mapOf(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG to false,
                ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG to false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "none",
                ConsumerConfig.ISOLATION_LEVEL_CONFIG to "read_committed",
                ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG to (FundsLedgerBatch.MAX_CANONICAL_BYTES + 64 * 1024).toInt(),
            )
        return KafkaConsumer(settings, StringDeserializer(), ByteArrayDeserializer())
    }

    override fun close() {
        closed = true
        activeConsumer?.wakeup()
        thread.join(5_000)
        if (thread.isAlive) {
            thread.interrupt()
            thread.join(5_000)
        }
        check(!thread.isAlive) { "Kafka 원장 저장 작업을 종료하지 못했습니다" }
    }

    private companion object {
        const val METADATA_TIMEOUT_MS = 5_000
        val POLL_TIMEOUT: Duration = Duration.ofMillis(100)
    }
}
