package com.exchange.core.trading.runtime

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint

internal class AdmissionLedger(
    initialBalances: List<Balance>,
    evictDurableTransactions: Boolean,
) {
    private val balances: MutableMap<TradingBalanceKey, Balance> = linkedMapOf()
    private val ledgerTransactions: MutableList<LedgerTransaction> =
        if (evictDurableTransactions) java.util.LinkedList() else mutableListOf()
    private val transactionIds = mutableSetOf<String>()
    private val sourceEventIds = mutableSetOf<String>()
    private val preparations: MutableMap<String, BalancePreparationRecord> = linkedMapOf()
    private val usedBalances =
        initialBalances
            .filter { it.available != Amount.ZERO }
            .map {
                TradingBalanceKey(
                    it.userId,
                    it.assetId,
                )
            }.toMutableSet()

    val transactionCount: Int get() = ledgerTransactions.size
    val transactionIdCount: Int get() = transactionIds.size
    val sourceEventCount: Int get() = sourceEventIds.size
    val preparationCount: Int get() = preparations.size

    init {
        initialBalances.forEach { balance ->
            require(balance.hold == Amount.ZERO) { "초기 예약이 없는 상태의 hold는 0이어야 합니다" }
            val key = TradingBalanceKey(balance.userId, balance.assetId)
            require(key !in balances) { "초기 사용자·자산 잔고가 중복됐습니다" }
            balances[key] = balance
        }
    }

    fun isEmpty(): Boolean = balances.isEmpty() && preparations.isEmpty() && usedBalances.isEmpty()

    fun balances(): List<Balance> = java.util.List.copyOf(balances.values)

    fun usedBalanceKeys(): List<TradingBalanceKey> = usedBalances.toList()

    fun preparations(): List<BalancePreparationRecord> = java.util.List.copyOf(preparations.values)

    fun transactions(): List<LedgerTransaction> = java.util.List.copyOf(ledgerTransactions)

    fun previousPreparation(id: String): BalancePreparationRecord? = preparations[id]

    fun containsTransactionId(id: String): Boolean = id in transactionIds

    fun containsSourceEventId(id: String): Boolean = id in sourceEventIds

    fun balance(
        userId: UserId,
        assetId: AssetId,
    ): Balance = balances[TradingBalanceKey(userId, assetId)] ?: Balance(userId, assetId, Amount.ZERO, Amount.ZERO)

    fun unusedOpeningBalance(
        key: TradingBalanceKey,
        opening: OpeningBalance,
        orders: AdmissionOrderIndex,
    ): Balance {
        val current = balances[key] ?: Balance(opening.userId, opening.assetId, Amount.ZERO, Amount.ZERO)
        val hasHistory =
            key in usedBalances ||
                preparations.values.any { it.result.opening.userId == opening.userId && it.result.opening.assetId == opening.assetId } ||
                orders.hasReservation(opening.userId, opening.assetId)
        opening.requireUnused(current, hasHistory)
        return current
    }

    fun recordOpening(
        key: TradingBalanceKey,
        next: Balance,
        record: BalancePreparationRecord,
    ) {
        balances[key] = next
        preparations[record.result.opening.preparationId] = record
        recordTransaction(record.transaction)
        usedBalances.add(key)
    }

    fun recordTransaction(transaction: LedgerTransaction) {
        transactionIds.add(transaction.ledgerTransactionId)
        sourceEventIds.add(transaction.sourceEventId)
        ledgerTransactions.add(transaction)
    }

    fun setReservedBalance(
        key: TradingBalanceKey,
        next: Balance,
    ) {
        balances[key] = next
    }

    fun recordReservation(
        key: TradingBalanceKey,
        transaction: LedgerTransaction,
    ) {
        ledgerTransactions.add(transaction)
        usedBalances.add(key)
        transactionIds.add(transaction.ledgerTransactionId)
        sourceEventIds.add(transaction.sourceEventId)
    }

    fun settleBalance(next: Balance) {
        val key = TradingBalanceKey(next.userId, next.assetId)
        balances[key] = next
        usedBalances.add(key)
    }

    fun restore(checkpoint: TradingCheckpoint) {
        for (balance in checkpoint.balances) balances[TradingBalanceKey(balance.userId, balance.assetId)] = balance
        usedBalances.addAll(checkpoint.usedBalances)
    }

    fun evictPreparation(record: BalancePreparationRecord) {
        preparations.remove(record.result.opening.preparationId)
    }

    fun evictTransactions(transactions: List<LedgerTransaction>) {
        for (transaction in transactions) {
            transactionIds.remove(transaction.ledgerTransactionId)
            sourceEventIds.remove(transaction.sourceEventId)
        }
        for (transaction in transactions) {
            check(ledgerTransactions.first() === transaction) { "history ledger append order changed" }
            ledgerTransactions.removeAt(0)
        }
    }
}
