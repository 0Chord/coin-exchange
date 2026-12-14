package com.exchange.core.api.trading.infrastructure.kafka

import com.exchange.core.api.trading.application.port.FundsLedgerPublisher
import com.exchange.core.api.trading.application.port.LedgerPublicationFrame
import com.exchange.core.api.trading.application.port.LedgerPublicationPosition
import com.exchange.core.api.trading.application.port.PreencodedLedgerPublicationFrame
import com.exchange.core.api.trading.infrastructure.codec.FundsLedgerBatchCodec
import com.exchange.core.trading.request.topology.ClusterLineage
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.clients.producer.RecordMetadata
import org.apache.kafka.common.TopicPartition
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal fun interface KafkaLedgerFrameEncoder {
    fun encode(
        frame: LedgerPublicationFrame,
        topic: String,
        sourceKey: String,
    ): ProducerRecord<String, ByteArray>?
}

internal fun interface KafkaPreencodedLedgerRecord {
    fun record(
        frame: PreencodedLedgerPublicationFrame,
        topic: String,
        sourceKey: String,
    ): ProducerRecord<String, ByteArray>
}

/** 한 자금 출처의 원장과 발행 위치를 같은 Kafka 트랜잭션에서 확정한다. */
internal class KafkaFundsLedgerPublisher(
    private val sourceLineage: ClusterLineage,
    private val producer: Producer<String, ByteArray>,
    private val positionReader: Consumer<String, ByteArray>,
    private val ledgerTopic: String,
    positionTopic: String,
    private val readEndOffsets: (List<TopicPartition>) -> Map<TopicPartition, Long>,
    private val newTopics: Boolean = false,
    private val checkOwnership: (() -> ConsumerGroupMetadata)? = null,
    private val frameEncoder: KafkaLedgerFrameEncoder? = null,
    private val preencodedRecord: KafkaPreencodedLedgerRecord? = null,
) : FundsLedgerPublisher {
    private val sourceKey = "${sourceLineage.high}:${sourceLineage.low}"
    private val ledgerPartition = TopicPartition(ledgerTopic, 0)
    private val positionPartition = TopicPartition(positionTopic, 0)
    private var state = State.NEW

    init {
        require(ledgerTopic.isNotBlank() && positionTopic.isNotBlank() && ledgerTopic != positionTopic)
        require(frameEncoder == null || newTopics) { "실험용 프레임 코덱은 별도로 생성한 토픽에서만 사용합니다" }
        require(preencodedRecord == null || (newTopics && frameEncoder != null))
    }

    override fun resumePosition(): LedgerPublicationPosition? {
        check(state == State.NEW) { "Kafka 원장 발행 작업은 새 인스턴스로 시작해야 합니다" }
        state = State.UNUSABLE
        checkOwnership?.invoke()
        producer.initTransactions()
        checkOwnership?.invoke()
        val partitions = listOf(ledgerPartition, positionPartition)
        for (partition in partitions) {
            val metadata = positionReader.partitionsFor(partition.topic(), POSITION_READ_TIMEOUT)
            check(metadata.map { it.partition() } == listOf(0)) { "Kafka 원장 및 발행 위치 토픽에는 각각 파티션 하나가 필요합니다: ${partition.topic()}" }
        }
        // read_committed의 끝은 앞 트랜잭션의 완료 표시가 도착할 때까지 실제 로그 끝보다 낮을 수 있다.
        val ends = readEndOffsets(partitions)
        val saved = readPublishedPosition(ends.getValue(positionPartition))
        if (saved == null) {
            // 실패한 첫 트랜잭션도 오프셋을 남긴다. 조회하는 동안 토픽 앞부분이 삭제됐는지 마지막에 확인한다.
            val canStartFromFirst =
                newTopics && !hasCommittedLedger(ends.getValue(ledgerPartition)) &&
                    positionReader.beginningOffsets(partitions, POSITION_READ_TIMEOUT).values.all { it == 0L }
            check(canStartFromFirst) {
                "Kafka 발행 위치가 없습니다. 이력이 보존되고 확정 기록이 없는 새 토픽에서만 처음부터 발행할 수 있습니다. 출처=$sourceKey"
            }
        }
        state = State.READY
        return saved
    }

    override fun publish(frames: List<LedgerPublicationFrame>) {
        check(state == State.READY) { "Kafka 원장 발행 작업을 먼저 시작해야 합니다. 실패한 작업은 재사용할 수 없습니다" }
        require(frames.isNotEmpty() && frames.all { it.batches.first().lineage == sourceLineage }) {
            "발행할 분개가 없거나 자금 출처가 다릅니다"
        }
        publishTransaction(frames.last().position) { sent ->
            for (frame in frames) {
                val packed = frameEncoder?.encode(frame, ledgerTopic, sourceKey)
                if (packed == null) {
                    for (batch in frame.batches) {
                        sent.add(producer.send(ProducerRecord(ledgerTopic, 0, sourceKey, FundsLedgerBatchCodec.encode(batch))))
                    }
                } else {
                    check(packed.topic() == ledgerTopic && packed.partition() == 0 && packed.key() == sourceKey)
                    sent.add(producer.send(packed))
                }
            }
        }
    }

    fun publishPreencoded(
        frames: List<PreencodedLedgerPublicationFrame>,
        checkCache: () -> Unit,
    ) {
        check(state == State.READY)
        val encoder = checkNotNull(preencodedRecord)
        require(frames.isNotEmpty() && frames.all { it.lineage == sourceLineage })
        publishTransaction(frames.last().position, checkCache) { sent ->
            for (frame in frames) {
                val record = encoder.record(frame, ledgerTopic, sourceKey)
                check(record.topic() == ledgerTopic && record.partition() == 0 && record.key() == sourceKey)
                sent.add(producer.send(record))
            }
        }
    }

    private inline fun publishTransaction(
        position: LedgerPublicationPosition,
        checkCache: () -> Unit = {},
        send: (MutableList<Future<RecordMetadata>>) -> Unit,
    ) {
        // 커밋 결과가 불확실하면 다음 담당자가 같은 트랜잭션 ID로 초기화한 뒤 확정 위치를 다시 읽는다.
        state = State.UNUSABLE
        checkOwnership?.invoke()
        checkCache()
        producer.beginTransaction()
        val sent = ArrayList<Future<RecordMetadata>>()
        send(sent)
        val positionBytes = ByteBuffer.allocate(2 * Long.SIZE_BYTES)
        positionBytes.putLong(position.logPosition)
        positionBytes.putLong(position.ledgerSequence)
        val checkpoint = producer.send(ProducerRecord(positionPartition.topic(), 0, sourceKey, positionBytes.array()))
        // 위치 토픽에는 한 건만 보내므로 기본 linger까지 기다리지 않고 이 묶음을 전송한다.
        producer.flush()
        for (result in sent) result.get(POSITION_READ_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        val checkpointOffset = checkpoint.get(POSITION_READ_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).offset()
        val member = checkOwnership?.invoke()
        if (member != null) {
            // 그룹 세대를 같은 트랜잭션에서 검증한다. Archive 복구 기준은 여전히 위치 레코드다.
            producer.sendOffsetsToTransaction(mapOf(positionPartition to OffsetAndMetadata(checkpointOffset + 1)), member)
        }
        checkCache()
        producer.commitTransaction()
        state = State.READY
    }

    private fun hasCommittedLedger(end: Long): Boolean {
        if (end == 0L) return false
        val partitions = listOf(ledgerPartition)
        positionReader.assign(partitions)
        positionReader.seekToBeginning(partitions)
        val deadline = System.nanoTime() + POSITION_READ_TIMEOUT.toNanos()
        while (positionReader.position(ledgerPartition, POSITION_READ_TIMEOUT) < end) {
            checkOwnership?.invoke()
            check(System.nanoTime() - deadline < 0L) { "Kafka 원장 토픽의 끝 오프셋 $end 에 도달하지 못했습니다" }
            if (!positionReader.poll(Duration.ofMillis(100)).isEmpty) return true
        }
        return false
    }

    private fun readPublishedPosition(end: Long): LedgerPublicationPosition? {
        val partitions = listOf(positionPartition)
        positionReader.assign(partitions)
        positionReader.seekToBeginning(partitions)
        var previousOffset = positionReader.position(positionPartition, POSITION_READ_TIMEOUT)
        var deadline = System.nanoTime() + POSITION_READ_TIMEOUT.toNanos()
        var saved: LedgerPublicationPosition? = null
        while (previousOffset < end) {
            checkOwnership?.invoke()
            check(System.nanoTime() - deadline < 0L) { "Kafka 원장 발행 위치 조회가 끝 오프셋 $end 에 도달하지 못했습니다" }
            val records = positionReader.poll(Duration.ofMillis(100))
            for (record in records.records(positionPartition)) {
                if (record.offset() >= end) break
                check(record.key() == sourceKey) { "Kafka 원장 발행 위치의 자금 출처가 다릅니다. 출처=${record.key()}" }
                val value = record.value()
                check(value != null && value.size == 2 * Long.SIZE_BYTES) { "Kafka 원장 발행 위치의 형식이 올바르지 않습니다" }
                val bytes = ByteBuffer.wrap(value)
                val logPosition = bytes.long
                val sequence = bytes.long
                check(saved == null || (logPosition > saved.logPosition && sequence > saved.ledgerSequence)) {
                    "Kafka에 기록된 원장 발행 위치가 전진하지 않았습니다"
                }
                saved = LedgerPublicationPosition(logPosition = logPosition, ledgerSequence = sequence)
            }
            val nextOffset = positionReader.position(positionPartition, POSITION_READ_TIMEOUT)
            if (nextOffset > previousOffset) deadline = System.nanoTime() + POSITION_READ_TIMEOUT.toNanos()
            previousOffset = nextOffset
        }
        return saved
    }

    override fun close() {
        state = State.UNUSABLE
        try {
            producer.close(Duration.ZERO)
        } finally {
            positionReader.close(CloseOptions.timeout(Duration.ZERO))
        }
    }

    private enum class State { NEW, READY, UNUSABLE }

    private companion object {
        val POSITION_READ_TIMEOUT: Duration = Duration.ofSeconds(10)
    }
}
