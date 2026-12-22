package com.exchange.core.benchmark

import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.funding.state.FundsArchiveFacts
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.SettlementFact
import java.security.MessageDigest
import java.util.HexFormat

/** 측정 중에는 원본만 수집하고 대조는 측정 후에 수행한다. */
internal class PolicyBenchLedger : FundsArchiveFacts {
    private val journal = ArrayList<LedgerTransaction>()

    override fun admission(fact: FundsOrderDispatch) = Unit

    override fun settlement(
        fact: SettlementFact,
        position: Long,
        transactions: List<LedgerTransaction>,
    ) = ledger(position, transactions)

    override fun ledger(
        position: Long,
        transactions: List<LedgerTransaction>,
    ) {
        journal.addAll(transactions)
    }

    fun verify(
        fills: Int,
        resting: Int,
    ): String {
        val totals = journal.groupingBy { it.transactionType }.eachCount()
        check(totals[LedgerTransactionType.OPENING] == 2)
        check(totals[LedgerTransactionType.RESERVE] == 2 * fills + resting)
        check(totals[LedgerTransactionType.SETTLEMENT] == fills)
        val identifiers = HashSet<String>()
        val digest = MessageDigest.getInstance("SHA-256")
        for (transaction in journal) {
            check(identifiers.add(transaction.ledgerTransactionId))
            val header =
                listOf(transaction.ledgerTransactionId, transaction.sourceEventId, transaction.transactionType, transaction.occurredAt)
            digest.update(header.joinToString("|").toByteArray())
            for (postings in transaction.postings.groupBy { it.assetId }.values) {
                val debit = postings.filter { it.side == LedgerPostingSide.DEBIT }.sumOf { it.amount.value }
                val credit = postings.filter { it.side == LedgerPostingSide.CREDIT }.sumOf { it.amount.value }
                check(debit == credit && debit > 0)
            }
            for (posting in transaction.postings) digest.update(posting.toString().toByteArray())
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}
