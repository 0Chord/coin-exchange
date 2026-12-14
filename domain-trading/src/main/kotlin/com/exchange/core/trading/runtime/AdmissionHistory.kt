package com.exchange.core.trading.runtime

import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryStore.PreparedTradingHistoryBatch

internal fun AdmissionBook.recordCompletion(completion: TradingCompletion) {
    if (historyStore == null) return
    mutate {
        appendHistory(
            TradingHistoryBatch(
                nextHistoryOrdinal(),
                completion = completion,
                reservations = completion.settlement.reservationChanges.map { it.next },
                ledgerTransactions = completion.settlement.settlements.map { it.transaction },
            ),
        )
    }
}

internal fun AdmissionBook.prepareHistoryCapacity() {
    if (historyStore == null) return
    try {
        drainHistory()
        if (historyFull) {
            // 저장을 확인한 연속 구간 하나의 용량을 비운다. 이후 쓰기는 병렬로 계속될 수 있다.
            val target = oldestStagedOrdinal
            val durable = historyStore.awaitDurable(target)
            check(durable in target..lastHistoryOrdinal) { "invalid history capacity acknowledgement" }
            drainHistory()
            check(!historyFull) { "history staging did not drain" }
        }
    } catch (failure: Throwable) {
        block()
        throw failure
    }
}

/** 추가 명령이 오지 않아도 영속 저장을 명시적으로 기다리는 장벽이다. */
internal fun AdmissionBook.flushHistory() {
    checkUsable()
    val store = historyStore ?: return
    try {
        val durable = store.flush()
        check(durable == lastHistoryOrdinal) { "history flush did not acknowledge all appends" }
        drainHistory()
    } catch (failure: Throwable) {
        block()
        throw failure
    }
}

internal fun AdmissionBook.nextHistoryOrdinal(): Long = if (historyStore == null) 0L else Math.addExact(lastHistoryOrdinal, 1L)

internal fun AdmissionBook.appendHistory(batch: TradingHistoryBatch) {
    val store = historyStore ?: return
    try {
        check(batch.ordinal == Math.addExact(lastHistoryOrdinal, 1L))
        batch.admission?.let { record ->
            val order = record.candidate.order
            check(retainedAdmission(order.marketId, order.orderId) === record) { "history admission is not the live original" }
        }
        batch.completion?.let { completion ->
            val original = completion.admission
            val order = original.candidate.order
            check(retainedAdmission(order.marketId, order.orderId) === original) { "history completion is not the live original" }
        }
        val reservationSequences =
            batch.reservations.map { reservation ->
                checkNotNull(retainedAdmission(reservation.marketId, reservation.orderId)) {
                    "history reservation has no live original"
                }.sequence
            }
        store.appendPrepared(PreparedTradingHistoryBatch(store, batch, reservationSequences))
        stageHistory(batch)
        drainHistory()
    } catch (failure: Throwable) {
        block()
        throw failure
    }
}
