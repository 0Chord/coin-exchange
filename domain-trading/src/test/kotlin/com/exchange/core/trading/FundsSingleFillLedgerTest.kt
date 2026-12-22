package com.exchange.core.trading

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.Side
import com.exchange.core.settlement.ProvedSingleFillLedger
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FundsSingleFillLedgerTest {
    @Test
    fun `단일 체결의 지연 분개는 즉시 분개와 같고 재전송해도 한 번만 전달된다`() {
        assertSameTransaction(execute(deferLedger = false), execute(deferLedger = true))
    }

    @Test
    fun `조회 이력을 함께 남기면 지연 요청이 있어도 완성된 분개를 한 번만 기록한다`() {
        assertSameTransaction(execute(deferLedger = false), execute(deferLedger = true, captureQuery = true))
    }

    @Test
    fun `한 사용자가 양쪽 주문의 잔고를 공유하면 단일 체결도 분개를 미루지 않는다`() {
        val f = FundsResultTestFixture(makerPpm = 10_000, takerPpm = 20_000, inputContractVersion = 2)
        val facts = RecordingFacts(deferLedger = true, captureQuery = false)
        val funds = f.owner(archiveFacts = facts)
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.buyer, f.a.baseAssetId, 1)
        val sell = f.match(matching, f.admit(funds, 1, f.buyer, Side.SELL))
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, sell).status)

        val buy = f.match(matching, f.admit(funds, 2))
        assertEquals(FundsResultStatus.APPLIED, funds.applyMatchingResult(buy, f.at, f.calculator, 42).status)
        assertEquals(FundsResultStatus.DUPLICATE, funds.applyMatchingResult(buy, f.at, f.calculator, 42).status)

        f.assertBalance(funds, f.buyer, f.quote, 997)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 1)
        assertEquals(1, facts.recorded.size)
        assertTrue(facts.deferred.isEmpty())
    }

    @Test
    fun `이전 입력 계약은 Archive 재생용 기록기를 연결할 수 없다`() {
        val previous = FundsResultTestFixture(inputContractVersion = 1)
        val facts = RecordingFacts(deferLedger = true, captureQuery = false)
        assertFailsWith<IllegalArgumentException> { previous.owner(archiveFacts = facts) }
    }

    private fun assertSameTransaction(
        expected: LedgerTransaction,
        actual: LedgerTransaction,
    ) {
        assertEquals(expected.ledgerTransactionId, actual.ledgerTransactionId)
        assertEquals(expected.sourceEventId, actual.sourceEventId)
        assertEquals(expected.transactionType, actual.transactionType)
        assertEquals(expected.occurredAt, actual.occurredAt)
        assertEquals(expected.postings, actual.postings)
    }

    private fun execute(
        deferLedger: Boolean,
        captureQuery: Boolean = false,
    ): LedgerTransaction {
        val f = FundsResultTestFixture(makerPpm = 10_000, takerPpm = 20_000, inputContractVersion = 2)
        val facts = RecordingFacts(deferLedger, captureQuery)
        val funds = f.owner(archiveFacts = facts)
        val matching = f.matching()
        f.fund(funds, f.buyer, f.quote, 1_000)
        f.fund(funds, f.seller, f.a.baseAssetId, 1)
        val sell = f.match(matching, f.admit(funds, 1, f.seller, Side.SELL))
        assertEquals(FundsResultStatus.APPLIED, f.apply(funds, sell).status)
        val buy = f.match(matching, f.admit(funds, 1))
        assertEquals(FundsResultStatus.APPLIED, funds.applyMatchingResult(buy, f.at, f.calculator, 42).status)
        assertEquals(FundsResultStatus.DUPLICATE, funds.applyMatchingResult(buy, f.at, f.calculator, 42).status)

        f.assertBalance(funds, f.buyer, f.quote, 898)
        f.assertBalance(funds, f.buyer, f.a.baseAssetId, 1)
        f.assertBalance(funds, f.seller, f.quote, 99)
        f.assertBalance(funds, f.seller, f.a.baseAssetId, 0)
        assertEquals(BigInteger.valueOf(3), funds.fundsRecoveryState().financial.feeRevenueByAsset[f.quote])
        if (deferLedger && !captureQuery) {
            assertTrue(facts.recorded.isEmpty())
            return facts.deferred.single().materialize()
        }
        assertTrue(facts.deferred.isEmpty())
        return facts.recorded.single()
    }

    private class RecordingFacts(
        deferLedger: Boolean,
        private val captureQuery: Boolean,
    ) : FundsArchiveFacts {
        val recorded = mutableListOf<LedgerTransaction>()
        val deferred = mutableListOf<ProvedSingleFillLedger>()
        override val capturesOrderQueryFacts = captureQuery
        override val defersSingleFillLedger = deferLedger

        override fun admission(fact: FundsOrderDispatch) = Unit

        override fun settlement(
            fact: SettlementFact,
            position: Long,
            transactions: List<LedgerTransaction>,
        ) {
            if (captureQuery && position == 42L) {
                assertEquals(fact.fills.single().transaction, transactions.single())
                recorded.addAll(transactions)
            } else {
                assertTrue(transactions.isEmpty())
            }
        }

        override fun ledger(
            position: Long,
            transactions: List<LedgerTransaction>,
        ) {
            if (position == 42L) {
                assertTrue(!captureQuery)
                recorded.addAll(transactions)
            }
        }

        override fun singleFillLedger(
            position: Long,
            fill: ProvedSingleFillLedger,
        ) {
            assertEquals(42L, position)
            deferred.add(fill)
        }
    }
}
