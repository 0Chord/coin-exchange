package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.topology.ClusterLineage
import org.apache.kafka.common.header.internals.RecordHeaders
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BenchmarkLedgerFrameCodecTest {
    private val lineage = ClusterLineage(1, 2)
    private val topic = BenchmarkLedgerFrameCodec.LEDGER_TOPIC
    private val asset = AssetId("USDT")
    private val postings =
        listOf(
            LedgerPosting("USER:buyer:USDT:AVAILABLE", asset, LedgerPostingSide.DEBIT, Amount(200)),
            LedgerPosting("USER:buyer:USDT:HOLD", asset, LedgerPostingSide.CREDIT, Amount(200)),
        )

    @Test
    fun `전송 캐시와 길이 캐시는 묶음 전송에서만 함께 켠다`() {
        validatePostingCaches(grouped = false, cachePostings = false, cachePostingLengths = false)
        validatePostingCaches(grouped = true, cachePostings = true, cachePostingLengths = true)
        validatePostingCaches(grouped = true, cachePostings = false, cachePostingLengths = false)
        assertFailsWith<IllegalArgumentException> {
            validatePostingCaches(grouped = true, cachePostings = true, cachePostingLengths = false)
        }
        assertFailsWith<IllegalArgumentException> {
            validatePostingCaches(grouped = true, cachePostings = false, cachePostingLengths = true)
        }
        assertFailsWith<IllegalArgumentException> {
            validatePostingCaches(grouped = false, cachePostings = true, cachePostingLengths = true)
        }
    }

    @Test
    fun `묶음은 같은 Archive 위치와 기존 분개 바이트 및 체크포인트를 보존한다`() {
        val batches = (4L..6L).map { batch(it) }
        val frame = LedgerPublicationFrame(batches)
        val record = assertNotNull(BenchmarkLedgerFrameCodec.encode(frame, topic, "1:2"))
        assertEquals(topic, record.topic())
        assertEquals(0, record.partition())
        assertEquals("1:2", record.key())
        val actual = BenchmarkLedgerFrameCodec.decode(record.headers(), record.value(), allowFrames = true)
        assertEquals(frame.position, LedgerPublicationFrame(actual).position)
        assertEquals(frame.batches.size, BenchmarkLedgerFrameCodec.entryCount(record.headers(), record.value(), true))
        for ((expected, decoded) in batches.zip(actual)) {
            assertContentEquals(FundsLedgerBatchCodec.encode(expected), FundsLedgerBatchCodec.encode(decoded))
        }
        val genesis = FundsLedgerBatch.GENESIS_DIGEST
        val digest = batches.fold(genesis) { prefix, entry -> entry.digestAfter(prefix) }
        assertEquals(digest, actual.fold(genesis) { prefix, entry -> entry.digestAfter(prefix) })
        assertFailsWith<IllegalArgumentException> {
            BenchmarkLedgerFrameCodec.decode(
                record.headers(),
                record.value(),
                allowFrames = false,
            )
        }
        assertFailsWith<IllegalArgumentException> { BenchmarkLedgerFrameCodec.encode(frame, "production-ledger", "1:2") }
    }

    @Test
    fun `단건과 큰 프레임은 기존 값을 쓰고 잘못된 묶음은 거절한다`() {
        val original = batch(7)
        assertNull(BenchmarkLedgerFrameCodec.encode(LedgerPublicationFrame(listOf(original)), topic, "1:2"))
        val legacy = FundsLedgerBatchCodec.encode(original)
        val singleton = BenchmarkLedgerFrameCodec.decode(RecordHeaders(), legacy, allowFrames = true).single()
        assertContentEquals(legacy, FundsLedgerBatchCodec.encode(singleton))

        val large = (8L..9L).map { batch(it, transactionCount = 5_500) }
        assertNull(BenchmarkLedgerFrameCodec.encode(LedgerPublicationFrame(large), topic, "1:2"))
        val small = LedgerPublicationFrame((10L..11L).map { batch(it) })
        val record = assertNotNull(BenchmarkLedgerFrameCodec.encode(small, topic, "1:2"))
        val bytes = record.value()
        val secondSequenceOffset = Int.SIZE_BYTES + FundsLedgerBatchCodec.encode(small.batches.first()).size + 2 * Long.SIZE_BYTES
        val corruptedSequence = bytes.copyOf().also { ByteBuffer.wrap(it).putLong(secondSequenceOffset, 12) }
        for (invalid in listOf(corruptedSequence, bytes.copyOf(bytes.size + 1), bytes.copyOf(bytes.size - 1))) {
            assertFailsWith<IllegalArgumentException> { BenchmarkLedgerFrameCodec.decode(record.headers(), invalid, allowFrames = true) }
        }
        val repeatedMarker = RecordHeaders(record.headers()).add(BenchmarkLedgerFrameCodec.FORMAT_HEADER, byteArrayOf(1))
        assertFailsWith<IllegalArgumentException> { BenchmarkLedgerFrameCodec.decode(repeatedMarker, bytes, allowFrames = true) }
    }

    @Test
    fun `같은 불변 분개 항목을 다시 써도 전체 묶음 바이트가 같다`() {
        val cached = BenchmarkLedgerFrameCodec.withCachedPostings()
        val changed = postings.map { it.copy(accountId = "한글-😀:${it.accountId}", amount = Amount(201)) }
        val first = LedgerPublicationFrame(listOf(batch(4), batch(5)))
        val later = LedgerPublicationFrame(listOf(batch(6, entries = changed), batch(7), batch(8, entries = changed)))

        for (frame in listOf(first, later, first)) {
            val old = assertNotNull(BenchmarkLedgerFrameCodec.encode(frame, topic, "1:2"))
            val actual = assertNotNull(cached.encode(frame, topic, "1:2"))
            assertContentEquals(old.value(), actual.value())
            val decoded = BenchmarkLedgerFrameCodec.decode(actual.headers(), actual.value(), allowFrames = true)
            assertEquals(frame.position, LedgerPublicationFrame(decoded).position)
        }

        assertNull(cached.encode(LedgerPublicationFrame(listOf(batch(9))), topic, "1:2"))
        val oversized = LedgerPublicationFrame((10L..11L).map { batch(it, transactionCount = 5_500) })
        assertNull(cached.encode(oversized, topic, "1:2"))
    }

    private fun batch(
        sequence: Long,
        transactionCount: Int = 1,
        entries: List<LedgerPosting> = postings,
    ): FundsLedgerBatch {
        val transactions =
            List(transactionCount) { index ->
                LedgerTransaction(
                    "transaction-$sequence-$index",
                    "fill-$sequence-$index",
                    LedgerTransactionType.SETTLEMENT,
                    Instant.EPOCH,
                    entries,
                )
            }
        return FundsLedgerBatch(lineage, sequence, logPosition = 3_200, transactions)
    }
}
