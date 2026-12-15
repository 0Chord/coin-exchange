package com.exchange.core.trading

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.Side
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.settlement.ProvedSingleFillLedger
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FundsSingleFillLedgerTest {
    @Test
    fun `단일 체결의 지연 분개는 즉시 분개와 같고 재전송해도 한 번만 전달된다`() {
        val immediate = execute(deferLedger = false)
        val deferred = execute(deferLedger = true)

        assertEquals(immediate.ledgerTransactionId, deferred.ledgerTransactionId)
        assertEquals(immediate.sourceEventId, deferred.sourceEventId)
        assertEquals(immediate.transactionType, deferred.transactionType)
        assertEquals(immediate.occurredAt, deferred.occurredAt)
        assertEquals(immediate.postings, deferred.postings)
    }

    private fun execute(deferLedger: Boolean): LedgerTransaction {
        val f = FundsResultTestFixture(makerPpm = 10_000, takerPpm = 20_000, inputContractVersion = 2)
        val recorded = mutableListOf<LedgerTransaction>()
        val deferred = mutableListOf<ProvedSingleFillLedger>()
        val facts =
            object : FundsArchiveFacts {
                override val capturesOrderQueryFacts = false
                override val defersSingleFillLedger = deferLedger

                override fun admission(fact: FundsOrderDispatch) = Unit

                override fun settlement(
                    fact: SettlementFact,
                    position: Long,
                    transactions: List<LedgerTransaction>,
                ) {
                    assertTrue(transactions.isEmpty())
                }

                override fun ledger(
                    position: Long,
                    transactions: List<LedgerTransaction>,
                ) {
                    if (position == 42L) recorded.addAll(transactions)
                }

                override fun singleFillLedger(
                    position: Long,
                    fill: ProvedSingleFillLedger,
                ) {
                    assertEquals(42L, position)
                    deferred.add(fill)
                }
            }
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
        if (deferLedger) {
            assertTrue(recorded.isEmpty())
            return deferred.single().materialize()
        }
        assertTrue(deferred.isEmpty())
        return recorded.single()
    }
}
