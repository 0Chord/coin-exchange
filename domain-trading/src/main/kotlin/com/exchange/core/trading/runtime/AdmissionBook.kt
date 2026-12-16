package com.exchange.core.trading.runtime

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryRetention
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint
import com.exchange.core.trading.request.execution.TradingWriteGuard

internal class AdmissionBook(
    initialBalances: List<Balance>,
    val historyStore: TradingHistoryStore?,
    historyBatchLimit: Int,
    private val onHistoryEvicted: (TradingHistoryBatch) -> Unit,
) {
    private val ledger: AdmissionLedger
    private val orders = AdmissionOrderIndex(releaseDurableSegments = historyStore != null)
    private val history = AdmissionHistoryBuffer(historyBatchLimit)
    private val requestRecords: MutableMap<AdmissionRequestKey, AdmissionRequestRecord> = linkedMapOf()
    private var preparedSettlement: PreparedSettlement? = null
    var lastSequence = 0L
        private set
    val lastHistoryOrdinal: Long get() = history.lastOrdinal
    val historyFull: Boolean get() = history.isFull
    val oldestStagedOrdinal: Long get() = history.oldestOrdinal
    private var checkpointRestored = false
    private var contextCheckInProgress = false

    private val writes = TradingWriteGuard()
    val isBlocked: Boolean get() = writes.isBlocked || preparedSettlement != null

    init {
        require(historyStore == null || historyStore.durableOrdinal == 0L) { "history requires a fresh live-state generation" }
        ledger = AdmissionLedger(initialBalances, evictDurableTransactions = historyStore != null)
    }

    fun hasRequest(
        userId: UserId,
        requestId: String,
    ): Boolean {
        checkUsable()
        return previousRequest(userId, requestId) != null
    }

    fun previousRequest(
        userId: UserId,
        requestId: String,
    ): AdmissionRequestRecord? = requestRecords[AdmissionRequestKey(userId, requestId)] ?: historyRead { findRequest(userId, requestId) }

    fun previousPreparation(preparationId: String): BalancePreparationRecord? =
        ledger.previousPreparation(preparationId) ?: historyRead { findPreparation(preparationId) }

    fun orderExists(key: TradingOrderKey): Boolean = orders[key] != null || historyRead { findAdmission(key.marketId, key.orderId) } != null

    fun unusedOpeningBalance(
        key: TradingBalanceKey,
        opening: OpeningBalance,
    ): Balance = ledger.unusedOpeningBalance(key, opening, orders)

    fun recordOpening(
        key: TradingBalanceKey,
        next: Balance,
        record: BalancePreparationRecord,
    ) {
        writes.checkActive()
        ledger.recordOpening(key, next, record)
    }

    fun recordAdmission(
        record: AdmissionRecord,
        request: AdmissionRequestRecord?,
    ) {
        writes.checkActive()
        val candidate = record.candidate
        val balanceKey = TradingBalanceKey(candidate.order.userId, candidate.nextBalance.assetId)
        ledger.setReservedBalance(balanceKey, candidate.nextBalance)
        orders.add(record)
        ledger.recordReservation(balanceKey, candidate.reserveTransaction)
        lastSequence = record.sequence
        if (request != null) recordRequest(request)
    }

    fun recordRequest(request: AdmissionRequestRecord) {
        writes.checkActive()
        requestRecords[AdmissionRequestKey(request.order.userId, request.requestId)] = request
    }

    fun snapshot(): AdmissionSnapshot {
        checkUsable()
        return AdmissionSnapshot(
            ledger.balances(),
            orders.allPending(),
            lastSequence,
            historyRead { requests().toList() }?.let(::immutableList) ?: immutableList(requestRecords.values),
            historyRead { preparations().toList() }?.let(::immutableList) ?: ledger.preparations(),
        )
    }

    fun pendingOrders(marketId: MarketId): List<AdmissionRecord> {
        checkUsable()
        return orders.pendingOrders(marketId)
    }

    internal fun accepted(sequence: Long): AdmissionRecord? {
        checkUsable()
        if (sequence <= 0) return null
        return orders[sequence] ?: historyRead { findAdmission(sequence) }
    }

    internal fun accepted(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord {
        checkUsable()
        return checkNotNull(
            orders[TradingOrderKey(marketId, orderId)] ?: historyRead { findAdmission(marketId, orderId) },
        ) { "승인 원본이 없습니다" }
    }

    internal fun firstPending(marketId: MarketId): AdmissionRecord? {
        checkUsable()
        return orders.firstPending(marketId)
    }

    internal fun currentReservation(
        marketId: MarketId,
        orderId: OrderId,
    ): OrderReservation {
        checkUsable()
        return orders.reservation(TradingOrderKey(marketId, orderId))
    }

    internal fun currentBalance(
        userId: UserId,
        assetId: AssetId,
    ): Balance {
        checkUsable()
        return ledger.balance(userId, assetId)
    }

    internal fun reservations(): List<OrderReservation> {
        checkUsable()
        return historyRead { reservations().toList() }?.let(::immutableList) ?: orders.reservations()
    }

    internal fun transactions(): List<LedgerTransaction> {
        checkUsable()
        return historyRead { transactions().toList() }?.let(::immutableList) ?: ledger.transactions()
    }

    internal fun block() {
        preparedSettlement = null
        writes.block()
    }

    internal fun acceptsContext(
        knownRequest: Boolean,
        checkContext: (Boolean) -> Boolean,
    ): Boolean {
        checkUsable()
        contextCheckInProgress = true
        val accepted =
            try {
                checkContext(knownRequest)
            } finally {
                contextCheckInProgress = false
            }
        checkUsable()
        return accepted
    }

    internal inline fun mutate(crossinline action: () -> Unit) {
        checkUsable()
        writes.mutate(action)
    }

    internal fun holdSettlement(preparation: PreparedSettlement) {
        checkUsable()
        preparedSettlement = preparation
    }

    /** 이 소유자가 발급한 준비만 한 번 반영한다. 다른 소유자의 반영이 실패하면 차단을 유지한다. */
    fun applySettlement(
        preparation: PreparedSettlement,
        beforeApply: () -> Unit,
    ) {
        check(preparedSettlement === preparation) { "이 상태의 미사용 정산 준비가 아닙니다" }
        preparedSettlement = null
        writes.mutate {
            beforeApply()
            writes.checkActive()
            val candidate = preparation.candidate
            candidate.balanceChanges.forEach { ledger.settleBalance(it.next) }
            candidate.reservationChanges.forEach { orders.updateReservation(it.next) }
            candidate.settlements.forEach { ledger.recordTransaction(it.transaction) }
        }
    }

    fun completePending(record: AdmissionRecord) {
        checkUsable()
        orders.completePending(record)
    }

    internal fun completion(sequence: Long): TradingCompletion? = historyRead { findCompletion(sequence) }

    internal fun completionHistory(): List<TradingCompletion>? = historyRead { completions().toList() }

    internal fun retainedAdmission(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord? = orders[TradingOrderKey(marketId, orderId)]

    fun checkpoint(
        matching: MatchingCheckpoint,
        completions: List<TradingCompletion>,
    ): TradingCheckpoint {
        checkUsable()
        check(historyStore != null) { "live checkpoint requires exact durable history" }
        history.requireDurable()
        return TradingCheckpoint(
            ledger.balances(),
            ledger.usedBalanceKeys(),
            orders.checkpointAdmissions(),
            orders.reservations(),
            orders.pendingSequences(),
            completions,
            lastSequence,
            lastHistoryOrdinal,
            matching,
        )
    }

    fun requireEmptyForRestore() {
        checkUsable()
        check(
            !checkpointRestored && lastSequence == 0L && history.isPristine() && ledger.isEmpty() &&
                orders.isEmpty() && requestRecords.isEmpty(),
        ) { "trading checkpoint requires an empty state" }
    }

    fun applyCheckpoint(checkpoint: TradingCheckpoint) {
        requireEmptyForRestore()
        mutate {
            ledger.restore(checkpoint)
            orders.restore(checkpoint)
            lastSequence = checkpoint.lastAdmissionSequence
            history.restore(checkpoint.historyOrdinal)
            checkpointRestored = true
        }
    }

    fun historyRetention(): TradingHistoryRetention {
        checkUsable()
        return TradingHistoryRetention(
            lastHistoryOrdinal,
            history.durableOrdinal,
            history.size,
            requestRecords.size,
            orders.recordCount,
            orders.reservationCount,
            ledger.transactionCount,
            ledger.transactionIdCount,
            ledger.sourceEventCount,
            ledger.preparationCount,
            orders.pendingCount,
            orders.activeCount,
        )
    }

    fun stageHistory(batch: TradingHistoryBatch) {
        writes.checkActive()
        orders.markTerminal(batch)
        history.stage(batch)
    }

    fun drainHistory() {
        val durable = historyStore?.durableOrdinal ?: return
        history.drain(durable) { batch ->
            onHistoryEvicted(batch)
            batch.request?.let { requestRecords.remove(AdmissionRequestKey(it.order.userId, it.requestId)) }
            batch.preparation?.let(ledger::evictPreparation)
            orders.evictTerminal(batch, history.durableOrdinal)
            ledger.evictTransactions(batch.ledgerTransactions)
        }
    }

    private inline fun <T> historyRead(read: TradingHistoryStore.() -> T): T? {
        val store = historyStore ?: return null
        try {
            return store.read()
        } catch (failure: Throwable) {
            block()
            throw failure
        }
    }

    fun checkUsable() {
        check(!isBlocked) { "반영 중 오류로 접수 상태가 차단됐습니다" }
        check(!contextCheckInProgress) { "접수 문맥 검사에서 상태에 재진입할 수 없습니다" }
    }

    fun checkUnusedTransaction(transaction: LedgerTransaction) {
        check(
            !ledger.containsTransactionId(transaction.ledgerTransactionId) &&
                historyRead { containsTransactionId(transaction.ledgerTransactionId) } != true,
        ) { "원장 거래 ID가 이미 사용됐습니다" }
        check(
            !ledger.containsSourceEventId(transaction.sourceEventId) && historyRead {
                containsSourceEventId(transaction.sourceEventId)
            } != true,
        ) { "원장 사건 ID가 이미 사용됐습니다" }
    }

    private fun <T> immutableList(values: Collection<T>): List<T> = java.util.List.copyOf(values)
}
