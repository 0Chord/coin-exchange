package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.codec.FundsLedgerBatchCodec
import com.exchange.core.trading.FundsLedgerBatch
import com.exchange.core.trading.TradingServiceRole
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerGroupMetadata
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.TimeUnit

internal data class LedgerPublicationPosition(
    val logPosition: Long,
    val ledgerSequence: Long,
) {
    init {
        require(logPosition > 0 && ledgerSequence > 0) { "Kafka 원장 발행 위치가 올바르지 않습니다" }
    }
}

/** 한 출처의 발행자가 전용으로 쓰는 작업이다. 발행자 ID는 재시작 후에도 같고, 위치 조회는 read_committed를 사용한다. */
internal class KafkaFundsLedgerPublication(
    private val source: SplitArchiveSource,
    configuration: SplitTradingConfiguration,
    private val producer: Producer<String, ByteArray>,
    private val positionReader: Consumer<String, ByteArray>,
    private val ledgerTopic: String,
    positionTopic: String,
    private val readEndOffsets: (List<TopicPartition>) -> Map<TopicPartition, Long>,
    private val checkOwnership: (() -> ConsumerGroupMetadata)? = null,
) : AutoCloseable {
    private val sourceKey = "${configuration.fundsLineage.high}:${configuration.fundsLineage.low}"
    private val ledgerPartition = TopicPartition(ledgerTopic, 0)
    private val positionPartition = TopicPartition(positionTopic, 0)
    private val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration)
    private var started = false
    private var readPosition: Long? = null
    private var publishedPosition: LedgerPublicationPosition? = null

    init {
        require(ledgerTopic.isNotBlank() && positionTopic.isNotBlank() && ledgerTopic != positionTopic)
    }

    fun start(newTopics: Boolean = false): LedgerPublicationPosition? {
        check(!started) { "Kafka 원장 발행 작업은 새 인스턴스로 시작해야 합니다" }
        started = true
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
            val beginnings = positionReader.beginningOffsets(partitions, POSITION_READ_TIMEOUT)
            check(newTopics && partitions.all { beginnings.getValue(it) == 0L && ends.getValue(it) == 0L }) {
                "Kafka 발행 위치가 없습니다. 새 원장과 위치 토픽이 모두 비어 있을 때만 처음부터 발행할 수 있습니다. 출처=$sourceKey"
            }
        } else {
            restoreThrough(saved)
        }
        publishedPosition = saved
        readPosition = saved?.logPosition ?: 0L
        return saved
    }

    fun publishThrough(throughPosition: Long): LedgerPublicationPosition? {
        require(throughPosition >= checkNotNull(readPosition))
        while (checkNotNull(readPosition) < throughPosition) {
            if (!publishNext(throughPosition)) break
        }
        return publishedPosition
    }

    /** 한 번에 검증된 Archive 구간 하나를 읽는다. 실제 운전에서는 출처가 제공하는 현재 상한을 따른다. */
    fun publishNext(throughPosition: Long? = null): Boolean {
        val archivePosition = checkNotNull(readPosition) { "Kafka 원장 발행 작업을 먼저 시작해야 합니다" }
        require(throughPosition == null || throughPosition >= archivePosition)
        checkOwnership?.invoke()
        // 실패하면 재생 상태를 계속 쓰지 않고 새 작업이 Kafka에 확정된 위치부터 복구한다.
        readPosition = null
        val ledgerFrames = ArrayList<List<FundsLedgerBatch>>()

        fun collect(frame: RecordedApplicationFrame) {
            val ledger = projection.apply(frame).ledger
            if (ledger.isNotEmpty()) ledgerFrames.add(ledger)
        }
        val read =
            if (throughPosition == null) {
                source.read(archivePosition, ::collect)
            } else {
                source.readThrough(archivePosition, throughPosition, ::collect)
            }
        check(read.position >= archivePosition && (throughPosition == null || read.position <= throughPosition))
        for (ledger in ledgerFrames) {
            publishFrame(ledger)
        }
        readPosition = read.position
        return read.position > archivePosition
    }

    private fun restoreThrough(saved: LedgerPublicationPosition) {
        var archivePosition = 0L
        var sequenceAtSavedPosition: Long? = null
        while (archivePosition < saved.logPosition) {
            checkOwnership?.invoke()
            val read =
                source.readThrough(archivePosition, saved.logPosition) { frame ->
                    val ledger = projection.apply(frame).ledger
                    if (frame.position == saved.logPosition) sequenceAtSavedPosition = ledger.lastOrNull()?.sequence
                }
            check(read.position > archivePosition) {
                "Kafka 발행 위치까지 Archive 기록을 읽을 수 없습니다. 기대=${saved.logPosition}, 읽은 위치=$archivePosition"
            }
            archivePosition = read.position
        }
        check(archivePosition == saved.logPosition && sequenceAtSavedPosition == saved.ledgerSequence) {
            "Kafka 발행 위치를 Archive에서 재현하지 못했습니다. 기대=$saved, 복원 위치=$archivePosition, 순번=$sequenceAtSavedPosition"
        }
    }

    private fun publishFrame(ledger: List<FundsLedgerBatch>) {
        val previous = publishedPosition
        val last = ledger.last()
        val position = LedgerPublicationPosition(logPosition = last.logPosition, ledgerSequence = last.sequence)
        check(position.logPosition > (previous?.logPosition ?: 0L)) { "Kafka 원장 발행 로그 위치가 전진하지 않았습니다. 위치=$position" }
        var previousSequence = previous?.ledgerSequence ?: 0L
        for (batch in ledger) {
            check(batch.logPosition == position.logPosition && batch.sequence - 1 == previousSequence) {
                "Kafka로 발행할 프레임의 원장 위치 또는 순번이 다릅니다. 위치=${batch.logPosition}, 순번=${batch.sequence}"
            }
            previousSequence = batch.sequence
        }

        checkOwnership?.invoke()
        producer.beginTransaction()
        val sent =
            ledger.map { batch ->
                producer.send(ProducerRecord(ledgerTopic, 0, sourceKey, FundsLedgerBatchCodec.encode(batch)))
            }
        val positionBytes = ByteBuffer.allocate(2 * Long.SIZE_BYTES)
        positionBytes.putLong(position.logPosition)
        positionBytes.putLong(position.ledgerSequence)
        val checkpoint = producer.send(ProducerRecord(positionPartition.topic(), 0, sourceKey, positionBytes.array()))
        for (result in sent) result.get(POSITION_READ_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        val checkpointOffset = checkpoint.get(POSITION_READ_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).offset()
        val member = checkOwnership?.invoke()
        if (member != null) {
            // 그룹 세대를 같은 트랜잭션에서 검증한다. Archive 복구 기준은 여전히 위치 레코드다.
            producer.sendOffsetsToTransaction(mapOf(positionPartition to OffsetAndMetadata(checkpointOffset + 1)), member)
        }
        producer.commitTransaction()
        publishedPosition = position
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
        started = true
        readPosition = null
        try {
            producer.close(Duration.ZERO)
        } finally {
            try {
                positionReader.close(CloseOptions.timeout(Duration.ZERO))
            } finally {
                source.close()
            }
        }
    }

    private companion object {
        val POSITION_READ_TIMEOUT: Duration = Duration.ofSeconds(10)
    }
}
