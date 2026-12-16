package com.exchange.core.api.ledger.stream.infrastructure.kafka

import com.exchange.core.api.ledger.stream.application.LedgerIngestionPage
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.port.FundsLedgerIngestionStore
import com.exchange.core.api.ledger.stream.application.port.LedgerIngestionPositionChangedException
import com.exchange.core.api.ledger.stream.application.port.LedgerIngestionStoreUnavailableException
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.topology.ClusterLineage
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.RetriableException
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.slf4j.LoggerFactory
import java.time.Duration

/** Kafka의 확정 분개를 PostgreSQL에 저장하고, PostgreSQL에 함께 커밋된 위치에서 이어 읽는다. */
class KafkaFundsLedgerIngestionWorker(
    private val bootstrapServers: String,
    private val ledgerTopic: String,
    private val fundsLineage: ClusterLineage,
    private val store: FundsLedgerIngestionStore,
    private val cutoverThrough: Long? = null,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val sourceKey = "${fundsLineage.high}:${fundsLineage.low}"
    private val partition = TopicPartition(ledgerTopic, 0)
    private val thread = Thread(::run, "kafka-funds-ledger-ingestion").apply { isDaemon = true }

    private val offsets = KafkaLedgerOffsets(bootstrapServers, partition)
    private var offset: Long? = null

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
            offset = null
            try {
                consumeFromStoredPosition()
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

    private fun consumeFromStoredPosition() {
        var position = if (cutoverThrough == null) store.readPosition() else store.readCutoverPosition()
        val initialOffset = position?.nextOffset ?: if (cutoverThrough == null) 0L else null
        offset = initialOffset
        val start = offsets.validate(position, initialOffset)
        offset = start.offset

        val consumer = openConsumer()
        activeConsumer = consumer
        try {
            if (closed) return
            consumer.assign(listOf(partition))
            if (position == null && cutoverThrough != null) {
                position = compareAndHandoff(consumer, start, cutoverThrough)
            }
            val nextOffset = position?.nextOffset ?: 0L
            consumer.seek(partition, nextOffset)
            offset = nextOffset
            logger.info("Kafka 원장 저장을 시작합니다. 출처={}, 다음 오프셋={}", sourceKey, nextOffset)
            consume(consumer, LedgerIngestionPage(store, start.source, position))
        } finally {
            activeConsumer = null
            if (closed) Thread.interrupted()
            consumer.close(CloseOptions.timeout(Duration.ofSeconds(2)))
        }
    }

    private fun consume(
        consumer: KafkaConsumer<String, ByteArray>,
        page: LedgerIngestionPage,
    ) {
        while (!closed) {
            for (record in consumer.poll(POLL_TIMEOUT)) {
                if (closed) return
                offset = record.offset()
                val batch = decodeRecord(record)
                if (page.needsCommitBefore(batch)) save(page)
                page.add(record.offset(), batch)
            }
            if (!closed) save(page)
        }
    }

    private fun save(page: LedgerIngestionPage) {
        offset = page.firstOffset ?: return
        page.commit()
        offset = page.nextOffset
    }

    private fun compareAndHandoff(
        consumer: KafkaConsumer<String, ByteArray>,
        start: KafkaStart,
        through: Long,
    ): LedgerIngestionPosition {
        consumer.seek(partition, start.offset)
        val deadline = System.nanoTime() + CUTOVER_TIMEOUT.toNanos()
        var sequence = 0L
        var logPosition = 0L
        var digest = FundsLedgerBatch.GENESIS_DIGEST
        while (!closed && System.nanoTime() - deadline < 0L) {
            for (record in consumer.poll(POLL_TIMEOUT)) {
                val batch = decodeRecord(record)
                check(batch.sequence == sequence + 1L && batch.followsLogPosition(logPosition)) {
                    "Kafka 전환 대조 중 순번 ${sequence + 1L}의 원장 또는 Archive 위치가 연속되지 않습니다"
                }
                sequence = batch.sequence
                logPosition = batch.logPosition
                digest = batch.digestAfter(digest)
                if (sequence == through) {
                    val position =
                        LedgerIngestionPosition(
                            start.source,
                            nextOffset = Math.addExact(record.offset(), 1L),
                            ledgerThrough = sequence,
                        )
                    offsets.validate(position, position.nextOffset)
                    check(!closed) { "Kafka 원장 저장이 종료되었습니다" }
                    return store.handoff(position, digest)
                }
            }
        }
        error("Kafka 확정 원장에서 전환 순번 $through 까지 확인할 수 없습니다. 확인한 순번=$sequence")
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
        val POLL_TIMEOUT: Duration = Duration.ofMillis(100)
        val CUTOVER_TIMEOUT: Duration = Duration.ofSeconds(20)
    }
}
