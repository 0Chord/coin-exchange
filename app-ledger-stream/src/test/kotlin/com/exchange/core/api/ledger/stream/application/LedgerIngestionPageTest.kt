package com.exchange.core.api.ledger.stream.application

import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionRecord
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource
import com.exchange.core.api.ledger.stream.application.port.FundsLedgerIngestionStore
import com.exchange.core.api.ledger.stream.application.port.LedgerIngestionStoreUnavailableException
import com.exchange.core.api.ledger.stream.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.request.topology.ClusterLineage
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerIngestionPageTest {
    private val source = LedgerIngestionSource("cluster", "ledger", "topic-id", 0)
    private val saved = LedgerIngestionPosition(source, nextOffset = 12, ledgerThrough = 5)

    @Test
    fun `Kafka 오프셋에 간격이 있어도 연속된 원장은 함께 저장하고 커밋 후에만 읽기 위치를 옮긴다`() {
        val sixth = batch(6)
        val seventh = batch(7)
        val page = LedgerIngestionPage(store, source, saved)
        page.add(13, sixth)
        assertFalse(page.needsCommitBefore(seventh))
        page.add(18, seventh)

        assertEquals(13L, page.firstOffset)
        assertEquals(12L, page.nextOffset)
        page.commit()
        assertNull(page.firstOffset)
        assertEquals(19L, page.nextOffset)
        page.commit()

        assertEquals(saved, expectedPosition)
        assertEquals(listOf(LedgerIngestionRecord(13, sixth), LedgerIngestionRecord(18, seventh)), writes.single())
    }

    @Test
    fun `DB 쓰기에 실패하면 저장 위치와 실패한 첫 오프셋을 보존한다`() {
        val page = LedgerIngestionPage(store, source, saved)
        page.add(13, batch(6))
        page.add(18, batch(7))
        offline = true

        assertFailsWith<LedgerIngestionStoreUnavailableException> { page.commit() }

        assertEquals(12L, page.nextOffset)
        assertEquals(13L, page.firstOffset)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `중복 또는 건너뛴 원장 순번을 직전 묶음에 섞지 않는다`() {
        val page = LedgerIngestionPage(store, source, saved)
        page.add(12, batch(6))
        assertTrue(page.needsCommitBefore(batch(6)))
        assertTrue(page.needsCommitBefore(batch(8)))
        page.commit()
        assertFalse(page.needsCommitBefore(batch(6)))
    }

    @Test
    fun `건수 한도까지는 한 묶음으로 저장하고 다음 건부터 새로 시작한다`() {
        val page = LedgerIngestionPage(store, source, initial = null)
        repeat(MAX_LEDGER_PAGE_ENTRIES) { index ->
            val next = batch(index + 1L)
            assertFalse(page.needsCommitBefore(next))
            page.add(index.toLong(), next)
        }
        val next = batch(MAX_LEDGER_PAGE_ENTRIES + 1L)
        assertTrue(page.needsCommitBefore(next))
        page.commit()
        assertEquals(MAX_LEDGER_PAGE_ENTRIES, writes.single().size)
        assertFalse(page.needsCommitBefore(next))
    }

    @Test
    fun `4 MiB까지 함께 저장하고 1바이트라도 넘으면 앞에서 끊는다`() {
        val page = LedgerIngestionPage(store, source, initial = null)
        val firstThree = (1L..3L).map { batch(it, trades = 4_096) }
        val exact = batch(4, trades = 4_095)
        val over = batch(4, trades = 4_095, lastIdSuffix = "x")
        val bytes = firstThree.sumOf { it.canonicalBytes }
        assertEquals(FundsLedgerRecovery.MAX_RETAINED_BYTES, bytes + exact.canonicalBytes)
        assertEquals(FundsLedgerRecovery.MAX_RETAINED_BYTES + 1, bytes + over.canonicalBytes)

        firstThree.forEach { page.add(it.sequence, it) }
        assertTrue(page.needsCommitBefore(over))
        assertFalse(page.needsCommitBefore(exact))
        page.add(4, exact)
        assertTrue(page.needsCommitBefore(batch(5)))
        page.commit()

        page.add(5, batch(5))
        assertFalse(page.needsCommitBefore(batch(6)))
    }

    private var expectedPosition: LedgerIngestionPosition? = null
    private val writes = mutableListOf<List<LedgerIngestionRecord>>()
    private var offline = false
    private val store =
        object : FundsLedgerIngestionStore {
            override fun readPosition(): LedgerIngestionPosition? = error("저장할 때 위치를 다시 읽지 않는다")

            override fun readCutoverPosition(): LedgerIngestionPosition? = error("저장 중 경로 전환을 호출했다")

            override fun handoff(
                position: LedgerIngestionPosition,
                prefixDigest: String,
            ): LedgerIngestionPosition = error("저장 중 경로 전환을 호출했다")

            override fun appendPage(
                expected: LedgerIngestionPosition?,
                source: LedgerIngestionSource,
                records: List<LedgerIngestionRecord>,
            ): LedgerIngestionPosition {
                assertEquals(this@LedgerIngestionPageTest.source, source)
                if (offline) throw LedgerIngestionStoreUnavailableException("저장 실패", IOException())
                expectedPosition = expected
                writes.add(records.toList())
                val last = records.last()
                return LedgerIngestionPosition(source, last.offset + 1, last.batch.sequence)
            }
        }

    private fun batch(
        sequence: Long,
        trades: Int = 1,
        lastIdSuffix: String = "",
    ): FundsLedgerBatch {
        val asset = AssetId("USDT")
        val postings =
            listOf(
                LedgerPosting("USER:buyer:USDT:HOLD", asset, LedgerPostingSide.DEBIT, Amount(100)),
                LedgerPosting("USER:seller:USDT:AVAILABLE", asset, LedgerPostingSide.CREDIT, Amount(100)),
            )
        val transactions =
            List(trades) { index ->
                val id = "ledger-$sequence-$index".padEnd(37, '_')
                LedgerTransaction(
                    if (index == trades - 1) id + lastIdSuffix else id,
                    "fill-$sequence-$index".padEnd(37, '_'),
                    LedgerTransactionType.SETTLEMENT,
                    Instant.EPOCH,
                    postings,
                )
            }
        return FundsLedgerBatch(ClusterLineage(1, 2), sequence, sequence * 64, transactions)
    }
}
