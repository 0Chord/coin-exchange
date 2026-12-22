package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.ledger.stream.infrastructure.kafka.KafkaLedgerFrameEncoder
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.ledger.SettlementFactCodec
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.header.Headers
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.IdentityHashMap

/** 별도 벤치마크 토픽에서 같은 Archive 프레임의 분개만 묶는다. */
internal object BenchmarkLedgerFrameCodec : KafkaLedgerFrameEncoder {
    const val LEDGER_TOPIC = "benchmark-funds-ledger-frames-v1"
    const val POSITION_TOPIC = "benchmark-funds-position-frames-v1"
    internal const val FORMAT_HEADER = "benchmark-ledger-frame-v1"
    private const val MAX_FRAME_ENTRIES = 4_096
    private val format = byteArrayOf(1)

    override fun encode(
        frame: LedgerPublicationFrame,
        topic: String,
        sourceKey: String,
    ): ProducerRecord<String, ByteArray>? = encodeFrame(frame, topic, sourceKey, null)

    /** 한 발행 작업에서 불변 목록의 기존 바이트를 다시 쓴다. 개별 거래의 식별자와 시각은 매번 기록한다. */
    fun withCachedPostings(): KafkaLedgerFrameEncoder {
        val write = PostingsEncodingCache()::write
        return KafkaLedgerFrameEncoder { frame, topic, sourceKey -> encodeFrame(frame, topic, sourceKey, write) }
    }

    private fun encodeFrame(
        frame: LedgerPublicationFrame,
        topic: String,
        sourceKey: String,
        cachedPostings: ((DataOutputStream, List<LedgerPosting>) -> Unit)?,
    ): ProducerRecord<String, ByteArray>? {
        require(topic == LEDGER_TOPIC)
        if (frame.batches.size !in 2..MAX_FRAME_ENTRIES) return null
        val maximumBytes = Int.SIZE_BYTES + frame.batches.sumOf { it.canonicalBytes }
        if (maximumBytes > FundsLedgerBatch.MAX_CANONICAL_BYTES) return null
        val buffer = ByteArrayOutputStream(maximumBytes.toInt())
        DataOutputStream(buffer).use { out ->
            out.writeInt(frame.batches.size)
            for (batch in frame.batches) FundsLedgerBatchCodec.write(out, batch, cachedPostings)
        }
        val payload = buffer.toByteArray()
        check(payload.size.toLong() <= maximumBytes)
        return ProducerRecord(topic, 0, sourceKey, payload).also { it.headers().add(FORMAT_HEADER, format.copyOf()) }
    }

    private class PostingsEncodingCache {
        private val entries = IdentityHashMap<List<LedgerPosting>, ByteArray>()

        fun write(
            output: DataOutputStream,
            postings: List<LedgerPosting>,
        ) {
            val cached = entries[postings]
            if (cached != null) {
                output.write(cached)
            } else if (entries.size == MAX_CACHED_POSTING_LISTS) {
                SettlementFactCodec.writePostings(output, postings)
            } else {
                val buffer = ByteArrayOutputStream(256)
                DataOutputStream(buffer).use { SettlementFactCodec.writePostings(it, postings) }
                val encoded = buffer.toByteArray()
                if (encoded.size <= MAX_CACHED_POSTING_BYTES) entries[postings] = encoded
                output.write(encoded)
            }
        }

        private companion object {
            const val MAX_CACHED_POSTING_LISTS = 256
            const val MAX_CACHED_POSTING_BYTES = 1_024
        }
    }

    fun entryCount(
        headers: Headers,
        payload: ByteArray,
        allowFrames: Boolean,
    ): Int {
        val markers = headers.headers(FORMAT_HEADER).iterator()
        if (!markers.hasNext()) return 1
        require(allowFrames && markers.next().value().contentEquals(format) && !markers.hasNext())
        require(payload.size.toLong() in Int.SIZE_BYTES.toLong()..FundsLedgerBatch.MAX_CANONICAL_BYTES)
        val count = ByteBuffer.wrap(payload).int
        require(count in 2..MAX_FRAME_ENTRIES && count <= (payload.size - Int.SIZE_BYTES) / 36)
        return count
    }

    fun decode(
        headers: Headers,
        payload: ByteArray,
        allowFrames: Boolean,
    ): List<FundsLedgerBatch> {
        val count = entryCount(headers, payload, allowFrames)
        if (count == 1) return listOf(FundsLedgerBatchCodec.decode(payload))
        return try {
            DataInputStream(ByteArrayInputStream(payload, Int.SIZE_BYTES, payload.size - Int.SIZE_BYTES)).use { input ->
                val batches = List(count) { FundsLedgerBatchCodec.read(input) }
                require(input.read() == -1)
                LedgerPublicationFrame(batches).batches
            }
        } catch (failure: IOException) {
            throw IllegalArgumentException("Kafka 시험용 묶음 분개를 읽을 수 없습니다", failure)
        }
    }
}
