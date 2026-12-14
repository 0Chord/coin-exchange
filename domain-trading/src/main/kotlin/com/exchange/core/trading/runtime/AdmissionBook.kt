package com.exchange.core.trading.runtime

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryRetention
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey
import com.exchange.core.trading.request.execution.TradingWriteGuard

internal class AdmissionBook(
    initialBalances: List<Balance>,
    val calculator: OrderAdmissionCalculator,
    val historyStore: TradingHistoryStore?,
    private val historyBatchLimit: Int,
    private val onHistoryEvicted: (TradingHistoryBatch) -> Unit,
) {
    private val balances: MutableMap<TradingBalanceKey, Balance> = linkedMapOf()
    private val records: MutableMap<TradingOrderKey, AdmissionRecord> = linkedMapOf()
    private val recordsBySequence = AdmissionSequenceIndex(releaseDurableSegments = historyStore != null)
    private val terminalOrdinals: MutableMap<TradingOrderKey, Long> = hashMapOf()
    private val pendingByMarket: MutableMap<MarketId, ArrayDeque<AdmissionRecord>> = linkedMapOf()
    private val currentReservations: MutableMap<TradingOrderKey, OrderReservation> = linkedMapOf()
    private val ledgerTransactions: MutableList<LedgerTransaction> = if (historyStore == null) mutableListOf() else java.util.LinkedList()
    private val transactionIds = mutableSetOf<String>()
    private val sourceEventIds = mutableSetOf<String>()
    private val requestRecords: MutableMap<AdmissionRequestKey, AdmissionRequestRecord> = linkedMapOf()
    private val preparations: MutableMap<String, BalancePreparationRecord> = linkedMapOf()
    private var preparedSettlement: PreparedSettlement? = null
    private val usedBalances =
        initialBalances
            .filter { it.available != Amount.ZERO }
            .map {
                TradingBalanceKey(
                    it.userId,
                    it.assetId,
                )
            }.toMutableSet()
    var lastSequence = 0L
        private set
    var lastHistoryOrdinal = 0L
        private set
    private var durableHistoryOrdinal = 0L
    private val historyBatches = ArrayDeque<TradingHistoryBatch>()
    val historyFull: Boolean get() = historyBatches.size >= historyBatchLimit
    val oldestStagedOrdinal: Long get() = historyBatches.first().ordinal
    private var checkpointRestored = false
    private var contextCheckInProgress = false

    private val writes = TradingWriteGuard()
    val isBlocked: Boolean get() = writes.isBlocked || preparedSettlement != null

    init {
        require(historyBatchLimit > 0) { "history batch limit must be positive" }
        require(historyStore == null || historyStore.durableOrdinal == 0L) { "history requires a fresh live-state generation" }
        initialBalances.forEach { balance ->
            require(balance.hold == Amount.ZERO) { "초기 예약이 없는 상태의 hold는 0이어야 합니다" }
            val key = TradingBalanceKey(balance.userId, balance.assetId)
            require(key !in balances) { "초기 사용자·자산 잔고가 중복됐습니다" }
            balances[key] = balance
        }
    }

    /** 차단 여부를 먼저 확인하고 요청 키의 존재만 조회한다. 원본 비교와 결과 판단은 admit에서 수행한다. */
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
        preparations[preparationId] ?: historyRead { findPreparation(preparationId) }

    fun orderExists(key: TradingOrderKey): Boolean = key in records || historyRead { findAdmission(key.marketId, key.orderId) } != null

    fun unusedOpeningBalance(
        key: TradingBalanceKey,
        opening: OpeningBalance,
    ): Balance {
        val current = balances[key] ?: Balance(opening.userId, opening.assetId, Amount.ZERO, Amount.ZERO)
        val hasHistory =
            key in usedBalances ||
                preparations.values.any { it.result.opening.userId == opening.userId && it.result.opening.assetId == opening.assetId } ||
                records.values.any { it.candidate.order.userId == opening.userId && it.candidate.reservation.assetId == opening.assetId }
        opening.requireUnused(current, hasHistory)
        return current
    }

    fun recordOpening(
        key: TradingBalanceKey,
        next: Balance,
        record: BalancePreparationRecord,
    ) {
        writes.checkActive()
        balances[key] = next
        preparations[record.result.opening.preparationId] = record
        recordLedger(record.transaction)
        usedBalances.add(key)
    }

    private fun recordLedger(transaction: LedgerTransaction) {
        transactionIds.add(transaction.ledgerTransactionId)
        sourceEventIds.add(transaction.sourceEventId)
        ledgerTransactions.add(transaction)
    }

    fun recordAdmission(
        record: AdmissionRecord,
        request: AdmissionRequestRecord?,
    ) {
        writes.checkActive()
        val candidate = record.candidate
        val balanceKey = TradingBalanceKey(candidate.order.userId, candidate.nextBalance.assetId)
        balances[balanceKey] = candidate.nextBalance
        val orderKey = indexAdmission(record, pending = true)
        currentReservations[orderKey] = candidate.reservation
        ledgerTransactions.add(candidate.reserveTransaction)
        usedBalances.add(balanceKey)
        transactionIds.add(candidate.reserveTransaction.ledgerTransactionId)
        sourceEventIds.add(candidate.reserveTransaction.sourceEventId)
        lastSequence = record.sequence
        if (request != null) recordRequest(request)
    }

    private fun indexAdmission(
        record: AdmissionRecord,
        pending: Boolean,
    ): TradingOrderKey {
        val order = record.candidate.order
        val orderKey = TradingOrderKey(order.marketId, order.orderId)
        records[orderKey] = record
        recordsBySequence.add(record)
        if (pending) pendingByMarket.getOrPut(order.marketId) { ArrayDeque() }.addLast(record)
        return orderKey
    }

    fun recordRequest(request: AdmissionRequestRecord) {
        writes.checkActive()
        requestRecords[AdmissionRequestKey(request.order.userId, request.requestId)] = request
    }

    /** 반환 목록은 내부 자료와 분리되며 이후 접수로 이미 반환한 값이 바뀌지 않는다. */
    fun snapshot(): AdmissionSnapshot {
        checkUsable()
        return AdmissionSnapshot(
            immutableList(balances.values),
            immutableList(pendingByMarket.values.flatMap { it }.sortedBy { it.sequence }),
            lastSequence,
            historyRead { requests().toList() }?.let(::immutableList) ?: immutableList(requestRecords.values),
            historyRead { preparations().toList() }?.let(::immutableList) ?: immutableList(preparations.values),
        )
    }

    fun pendingOrders(marketId: MarketId): List<AdmissionRecord> {
        checkUsable()
        return immutableList(pendingByMarket[marketId].orEmpty())
    }

    // 공통 소유자만 사용하는 참여 계약. 최초 기록을 현재 예약으로 덮어쓰지 않는다.
    internal fun accepted(sequence: Long): AdmissionRecord? {
        checkUsable()
        if (sequence <= 0) return null
        return recordsBySequence[sequence] ?: historyRead { findAdmission(sequence) }
    }

    internal fun accepted(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord {
        checkUsable()
        return checkNotNull(
            records[TradingOrderKey(marketId, orderId)] ?: historyRead { findAdmission(marketId, orderId) },
        ) { "승인 원본이 없습니다" }
    }

    internal fun firstPending(marketId: MarketId): AdmissionRecord? {
        checkUsable()
        return pendingByMarket[marketId]?.firstOrNull()
    }

    internal fun currentReservation(
        marketId: MarketId,
        orderId: OrderId,
    ): OrderReservation {
        checkUsable()
        return checkNotNull(currentReservations[TradingOrderKey(marketId, orderId)]) { "현재 예약이 없습니다" }
    }

    internal fun currentBalance(
        userId: UserId,
        assetId: AssetId,
    ): Balance {
        checkUsable()
        return balances[TradingBalanceKey(userId, assetId)] ?: Balance(userId, assetId, Amount.ZERO, Amount.ZERO)
    }

    internal fun reservations(): List<OrderReservation> {
        checkUsable()
        return historyRead { reservations().toList() }?.let(::immutableList) ?: immutableList(currentReservations.values)
    }

    internal fun transactions(): List<LedgerTransaction> {
        checkUsable()
        return historyRead { transactions().toList() }?.let(::immutableList) ?: immutableList(ledgerTransactions)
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
            candidate.balanceChanges.forEach {
                val key = TradingBalanceKey(it.next.userId, it.next.assetId)
                balances[key] = it.next
                usedBalances.add(key)
            }
            candidate.reservationChanges.forEach { currentReservations[TradingOrderKey(it.next.marketId, it.next.orderId)] = it.next }
            candidate.settlements.forEach { recordLedger(it.transaction) }
        }
    }

    fun completePending(record: AdmissionRecord) {
        checkUsable()
        val pending = checkNotNull(pendingByMarket[record.candidate.order.marketId])
        check(pending.first() === record) { "처리할 접수 순서가 다릅니다" }
        pending.removeFirst()
    }

    internal fun completion(sequence: Long): TradingCompletion? = historyRead { findCompletion(sequence) }

    internal fun completionHistory(): List<TradingCompletion>? = historyRead { completions().toList() }

    internal fun retainedAdmission(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord? = records[TradingOrderKey(marketId, orderId)]

    fun checkpoint(
        matching: MatchingCheckpoint,
        completions: List<TradingCompletion>,
    ): TradingCheckpoint {
        checkUsable()
        check(historyStore != null) { "live checkpoint requires exact durable history" }
        check(historyBatches.isEmpty() && durableHistoryOrdinal == lastHistoryOrdinal) { "checkpoint history is not durable" }
        check(currentReservations.values.all { it.status == OrderReservationStatus.ACTIVE }) { "checkpoint retained terminal state" }
        return TradingCheckpoint(
            balances.values.toList(),
            usedBalances.toList(),
            records.values.sortedBy { it.sequence },
            currentReservations.values.toList(),
            pendingByMarket.values
                .flatMap { it }
                .map { it.sequence }
                .sorted(),
            completions,
            lastSequence,
            lastHistoryOrdinal,
            matching,
        )
    }

    fun requireEmptyForRestore() {
        checkUsable()
        check(
            !checkpointRestored && lastSequence == 0L && lastHistoryOrdinal == 0L && balances.isEmpty() &&
                records.isEmpty() && currentReservations.isEmpty() && requestRecords.isEmpty() && preparations.isEmpty() &&
                pendingByMarket.isEmpty() && historyBatches.isEmpty() && usedBalances.isEmpty(),
        ) { "trading checkpoint requires an empty state" }
    }

    /** 공통 소유자가 전체 체크포인트를 검사한 뒤에만 호출한다. */
    fun applyCheckpoint(checkpoint: TradingCheckpoint) {
        requireEmptyForRestore()
        mutate {
            for (balance in checkpoint.balances) balances[TradingBalanceKey(balance.userId, balance.assetId)] = balance
            usedBalances.addAll(checkpoint.usedBalances)
            val pending = checkpoint.pendingAdmissionSequences.toHashSet()
            for (record in checkpoint.admissions) {
                indexAdmission(record, pending = record.sequence in pending)
            }
            for (reservation in checkpoint.reservations) {
                currentReservations[TradingOrderKey(reservation.marketId, reservation.orderId)] = reservation
            }
            lastSequence = checkpoint.lastAdmissionSequence
            lastHistoryOrdinal = checkpoint.historyOrdinal
            durableHistoryOrdinal = checkpoint.historyOrdinal
            checkpointRestored = true
        }
    }

    fun historyRetention(): TradingHistoryRetention {
        checkUsable()
        return TradingHistoryRetention(
            lastHistoryOrdinal,
            durableHistoryOrdinal,
            historyBatches.size,
            requestRecords.size,
            records.size,
            currentReservations.size,
            ledgerTransactions.size,
            transactionIds.size,
            sourceEventIds.size,
            preparations.size,
            pendingByMarket.values.sumOf { it.size },
            currentReservations.values.count { it.status == OrderReservationStatus.ACTIVE },
        )
    }

    fun stageHistory(batch: TradingHistoryBatch) {
        writes.checkActive()
        for (reservation in batch.reservations) {
            if (reservation.status != OrderReservationStatus.ACTIVE) {
                terminalOrdinals[TradingOrderKey(reservation.marketId, reservation.orderId)] = batch.ordinal
            }
        }
        lastHistoryOrdinal = batch.ordinal
        historyBatches.addLast(batch)
    }

    fun drainHistory() {
        val durable = historyStore?.durableOrdinal ?: return
        check(durable in durableHistoryOrdinal..lastHistoryOrdinal) { "invalid history durability acknowledgement" }
        durableHistoryOrdinal = durable
        while (historyBatches.isNotEmpty() && historyBatches.first().ordinal <= durable) {
            val batch = historyBatches.first()
            // 승인 참조를 해제하기 전에 소유자가 매칭 상태를 정리한다.
            onHistoryEvicted(batch)
            batch.request?.let { requestRecords.remove(AdmissionRequestKey(it.order.userId, it.requestId)) }
            batch.preparation?.let { preparations.remove(it.result.opening.preparationId) }
            for (reservation in batch.reservations) {
                if (reservation.status != OrderReservationStatus.ACTIVE) {
                    records[TradingOrderKey(reservation.marketId, reservation.orderId)]?.let(::evictTerminalAdmission)
                }
            }
            for (transaction in batch.ledgerTransactions) {
                transactionIds.remove(transaction.ledgerTransactionId)
                sourceEventIds.remove(transaction.sourceEventId)
            }
            for (transaction in batch.ledgerTransactions) {
                check(ledgerTransactions.first() === transaction) { "history ledger append order changed" }
                ledgerTransactions.removeAt(0)
            }
            historyBatches.removeFirst()
        }
    }

    private fun evictTerminalAdmission(record: AdmissionRecord) {
        val key = TradingOrderKey(record.candidate.order.marketId, record.candidate.order.orderId)
        if (currentReservations[key]?.status == OrderReservationStatus.ACTIVE) return
        if ((terminalOrdinals[key] ?: Long.MAX_VALUE) > durableHistoryOrdinal) return
        // 주문이 대기 큐를 떠난 뒤에만 예약이 종료 상태가 된다.
        records.remove(key)
        currentReservations.remove(key)
        terminalOrdinals.remove(key)
        recordsBySequence.remove(record.sequence)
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
            transaction.ledgerTransactionId !in transactionIds &&
                historyRead { containsTransactionId(transaction.ledgerTransactionId) } != true,
        ) { "원장 거래 ID가 이미 사용됐습니다" }
        check(
            transaction.sourceEventId !in sourceEventIds && historyRead {
                containsSourceEventId(transaction.sourceEventId)
            } != true,
        ) { "원장 사건 ID가 이미 사용됐습니다" }
    }

    private fun <T> immutableList(values: Collection<T>): List<T> = java.util.List.copyOf(values)
}
