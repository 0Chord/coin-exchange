package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.Side
import com.exchange.core.trading.funding.ledger.FundsLedger
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettledTrade
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.topology.ClusterLineage
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FundsLedgerTest {
    @Test
    fun `개시 분개 계정과 순서가 기존 원장 검증값을 유지한다`() {
        val opening = OpeningBalance("seed", UserId("구매자"), AssetId("KRW"), Amount(1000))
        val transaction = opening.transaction("open", Instant.EPOCH)
        val batch = FundsLedgerBatch(ClusterLineage(1, 2), 1, 64, listOf(transaction))

        assertEquals(
            "89e531e1eacbd8648e64633f11d8be1a4a2162eba8538adb0081ddad9185575b",
            batch.digestAfter(FundsLedgerBatch.GENESIS_DIGEST),
        )
    }

    @Test
    fun `긴 계정명과 다국어를 섞은 정산 묶음도 기존 바이트 순서로 해시를 연결한다`() {
        val asset = AssetId("USDT")
        val accounts = listOf("user:" + "A".repeat(1015), "user:" + "B".repeat(1016), "abc" + "한🧾".repeat(400), "판매자")
        val entries =
            accounts.mapIndexed { index, account ->
                LedgerTransaction(
                    "fill-$index",
                    "T:$index",
                    LedgerTransactionType.SETTLEMENT,
                    Instant.ofEpochSecond(-2, 987654321),
                    listOf(
                        LedgerPosting(account, asset, LedgerPostingSide.DEBIT, Amount(1234)),
                        LedgerPosting("user:2", asset, LedgerPostingSide.CREDIT, Amount(1234)),
                    ),
                )
            }
        val batch = FundsLedgerBatch(ClusterLineage(-7, 3), 42, Long.MAX_VALUE, entries)
        val first = batch.digestAfter("01ab".repeat(16))

        assertEquals("218eec63a29b51c393475b06c14cf0511f5a1c2721a6b2f046fd86c7d71790bb", first)
        assertEquals("d14cac29b25be218763b2d7b4375657b023eb1b67a8831545f74a8312b7bc2f5", batch.digestAfter(first))
        assertFailsWith<IllegalArgumentException> { batch.digestAfter(first.uppercase()) }
        assertEquals(first, batch.digestAfter("01ab".repeat(16)))
    }

    @Test
    fun `같은 분개 항목을 다시 써도 원장과 정산 크기는 정확한 UTF-8 값이다`() {
        val funds = ClusterLineage(1, 2)
        val market = MarketId("원화-BTC")
        val asset = AssetId("원화")
        val trade =
            TradeExecuted(
                market,
                1,
                OrderId("매도"),
                OrderId("매수"),
                UserId("판매자"),
                UserId("구매자"),
                Side.BUY,
                Price(100),
                Quantity(1),
            )
        val stream = MatchingResultStream(ClusterLineage(3, 4), funds, market, 1, 1)

        fun transaction(
            id: String,
            debitAccount: String,
        ) = LedgerTransaction(
            id,
            "MATCHING:${market.value}:1",
            LedgerTransactionType.SETTLEMENT,
            Instant.EPOCH,
            listOf(
                LedgerPosting(debitAccount, asset, LedgerPostingSide.DEBIT, Amount(100)),
                LedgerPosting("판매자:📗:받음", asset, LedgerPostingSide.CREDIT, Amount(100)),
            ),
        )

        fun sizeOf(vararg values: String): Long = values.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }

        for (debit in listOf("구매자:🧾:지급", "길".repeat(400), "구매자:🧾:지급")) {
            val entry = transaction("체결", debit)
            val transactionBytes =
                sizeOf(entry.ledgerTransactionId, entry.sourceEventId) +
                    entry.postings.sumOf { 32L + sizeOf(it.accountId, it.assetId.value) }
            val tradeBytes =
                sizeOf(
                    market.value,
                    trade.makerOrderId.value,
                    trade.takerOrderId.value,
                    trade.makerUserId.value,
                    trade.takerUserId.value,
                )
            val settled = SettledTrade(trade, entry, Amount(1), Amount(2))

            assertEquals(128L + transactionBytes, FundsLedgerBatch(funds, 1, 64, listOf(entry)).canonicalBytes)
            val settlement = SettlementFact(stream, 1, listOf(settled))
            assertEquals(224L + sizeOf(market.value) + tradeBytes + transactionBytes, settlement.canonicalBytes)
        }

        for (invalid in listOf("구매자\u0000", "구매자\uD800")) {
            val entry = transaction("체결", invalid)
            val settled = SettledTrade(trade, entry, Amount(1), Amount(2))
            assertFailsWith<IllegalArgumentException> { FundsLedgerBatch(funds, 1, 64, listOf(entry)) }
            assertFailsWith<IllegalArgumentException> { SettlementFact(stream, 1, listOf(settled)) }
        }
    }

    @Test
    fun `시장가 정산 뒤 최종 반환 한 건만 같은 원장 묶음에 보존한다`() {
        val lineage = ClusterLineage(1, 2)
        val asset = AssetId("USDT")

        fun transaction(
            id: String,
            type: LedgerTransactionType,
            source: String,
        ) = LedgerTransaction(
            id,
            source,
            type,
            Instant.EPOCH,
            listOf(
                LedgerPosting("USER:buyer:USDT:HOLD", asset, LedgerPostingSide.DEBIT, Amount(1)),
                LedgerPosting("USER:seller:USDT:AVAILABLE", asset, LedgerPostingSide.CREDIT, Amount(1)),
            ),
        )
        val settlement = transaction("settlement", LedgerTransactionType.SETTLEMENT, "MATCHING:BTC-USDT:1")
        val release = transaction("F5-release", LedgerTransactionType.RELEASE, "MARKET_ORDER_TERMINATED:F5-release")
        val batch = FundsLedgerBatch(lineage, 1, 64, listOf(settlement, release))
        val ledger = FundsLedger(lineage)
        ledger.record(batch)
        val restored = FundsLedger(lineage)
        restored.restore(ledger.snapshot())
        assertEquals(listOf(settlement, release), assertNotNull(restored.read(1)).transactions)
        assertEquals(ledger.progress(), restored.progress())
        assertFailsWith<IllegalArgumentException> { FundsLedgerBatch(lineage, 1, 64, listOf(release, settlement)) }
        assertFailsWith<IllegalArgumentException> { FundsLedgerBatch(lineage, 1, 64, listOf(settlement, release, settlement)) }
        val ordinaryRelease = transaction("ordinary-release", LedgerTransactionType.RELEASE, "ORDER_CANCELLED:ordinary-release")
        assertFailsWith<IllegalArgumentException> { FundsLedgerBatch(lineage, 1, 64, listOf(settlement, ordinaryRelease)) }
    }

    @Test
    fun `같은 정산 로그 위치의 일부를 확인해도 남은 원장 순번을 복원한다`() {
        val lineage = ClusterLineage(1, 2)
        val ledger = FundsLedger(lineage)
        val asset = AssetId("USDT")
        for (user in listOf("first", "second")) {
            val release =
                LedgerTransaction(
                    "release-$user",
                    "cancel-$user",
                    LedgerTransactionType.RELEASE,
                    Instant.EPOCH,
                    listOf(
                        LedgerPosting("USER:$user:USDT:HOLD", asset, LedgerPostingSide.DEBIT, Amount(100)),
                        LedgerPosting("USER:$user:USDT:AVAILABLE", asset, LedgerPostingSide.CREDIT, Amount(100)),
                    ),
                )
            ledger.record(assertNotNull(ledger.prepare(64L, listOf(release))))
        }

        assertTrue(ledger.acknowledge(1L))
        val restored = FundsLedger(lineage)
        restored.restore(ledger.snapshot())
        assertEquals(ledger.progress(), restored.progress())
        assertNull(restored.read(1L))
        val remaining = assertNotNull(restored.read(2L))
        assertEquals(64L, remaining.logPosition)
        assertEquals("release-second", remaining.transactions.single().ledgerTransactionId)
        assertFailsWith<IllegalArgumentException> { restored.prepare(63L, remaining.transactions) }
    }

    @Test
    fun `같은 접수 로그 위치의 두 예약을 서로 다른 원장 순번으로 저장하고 복원한다`() {
        val lineage = ClusterLineage(1, 2)
        val ledger = FundsLedger(lineage)
        val asset = AssetId("USDT")

        fun reserve(user: String) =
            LedgerTransaction(
                "reserve-$user",
                "order-$user",
                LedgerTransactionType.RESERVE,
                Instant.EPOCH,
                listOf(
                    LedgerPosting("USER:$user:USDT:AVAILABLE", asset, LedgerPostingSide.DEBIT, Amount(100)),
                    LedgerPosting("USER:$user:USDT:HOLD", asset, LedgerPostingSide.CREDIT, Amount(100)),
                ),
            )

        val first = assertNotNull(ledger.prepare(64L, listOf(reserve("first"))))
        ledger.record(first)
        val second = assertNotNull(ledger.prepare(64L, listOf(reserve("second"))))
        ledger.record(second)

        assertEquals(listOf(1L, 2L), ledger.snapshot().batches.map { it.sequence })
        assertEquals(second.digestAfter(first.digestAfter(FundsLedgerBatch.GENESIS_DIGEST)), ledger.progress().digest)
        assertFailsWith<IllegalArgumentException> { ledger.record(second) }
        assertFailsWith<IllegalArgumentException> { ledger.prepare(63L, listOf(reserve("third"))) }
        assertFailsWith<IllegalArgumentException> { ledger.prepare(0L, listOf(reserve("third"))) }

        assertTrue(ledger.acknowledge(1L))
        val saved = ledger.snapshot()
        assertEquals(64L, saved.retiredLogPosition)
        val restored = FundsLedger(lineage)
        restored.restore(saved)
        assertEquals(ledger.progress(), restored.progress())
        assertNull(restored.read(1L))
        val remaining = assertNotNull(restored.read(2L))
        assertEquals(64L, remaining.logPosition)
        assertEquals(second.transactions, remaining.transactions)
        assertEquals(first.digestAfter(FundsLedgerBatch.GENESIS_DIGEST), saved.retiredDigest)
        val third = assertNotNull(restored.prepare(65L, listOf(reserve("third"))))
        restored.record(third)
        assertTrue(restored.acknowledge(3L))
        val final = restored.snapshot()
        assertEquals(third.digestAfter(saved.digest), final.digest)
        assertEquals(final.digest, final.retiredDigest)
        assertTrue(final.batches.isEmpty())
        assertEquals(saved.digest, ledger.progress().digest)
    }

    @Test
    fun `원장 묶음의 로그 위치 중복을 거절하고 확인한 다음 순번부터 복원한다`() {
        val lineage = ClusterLineage(1, 2)
        val ledger = FundsLedger(lineage)
        val first = OpeningBalance("opening-1", UserId("user-1"), AssetId("USDT"), Amount(100))
        val second = OpeningBalance("opening-2", UserId("user-2"), AssetId("USDT"), Amount(100))
        val firstTransaction = first.transaction("ledger-1", Instant.EPOCH)
        val secondTransactions = listOf(second.transaction("ledger-2", Instant.EPOCH))
        ledger.record(assertNotNull(ledger.prepare(64L, listOf(firstTransaction))))

        val originalProgress = ledger.progress()
        assertFailsWith<IllegalArgumentException> { ledger.prepare(64L, secondTransactions) }
        assertFailsWith<IllegalArgumentException> { ledger.record(FundsLedgerBatch(lineage, 2L, 64L, secondTransactions)) }
        assertEquals(originalProgress, ledger.progress())

        ledger.record(assertNotNull(ledger.prepare(65L, secondTransactions)))

        assertTrue(ledger.acknowledge(1L))
        val saved = ledger.snapshot()
        assertEquals(1L, saved.retiredThrough)
        assertEquals(64L, saved.retiredLogPosition)
        assertEquals(2L, saved.batches.single().sequence)
        assertEquals(65L, saved.batches.single().logPosition)

        val restored = FundsLedger(lineage)
        restored.restore(saved)
        assertEquals(ledger.progress(), restored.progress())
        assertNull(restored.read(1L))
        assertEquals(secondTransactions, assertNotNull(restored.read(2L)).transactions)
        assertFailsWith<IllegalArgumentException> { restored.prepare(64L, secondTransactions) }
        assertFailsWith<IllegalArgumentException> { restored.prepare(65L, secondTransactions) }
        assertTrue(restored.acknowledge(2L))
        assertEquals(2L, restored.progress().retiredThrough)
        assertNull(restored.read(2L))
    }
}
