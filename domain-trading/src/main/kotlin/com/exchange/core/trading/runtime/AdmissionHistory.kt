package com.exchange.core.trading.runtime

import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryStore.PreparedTradingHistoryBatch

internal class AdmissionHistory(
    private val book: AdmissionBook,
) {
    fun appendOpening(record: BalancePreparationRecord) {
        if (book.historyStore == null) return
        appendHistory(TradingHistoryBatch(nextHistoryOrdinal(), preparation = record, ledgerTransactions = listOf(record.transaction)))
    }

    fun appendAdmission(
        record: AdmissionRecord,
        request: AdmissionRequestRecord?,
    ) {
        if (book.historyStore == null) return
        val candidate = record.candidate
        appendHistory(
            TradingHistoryBatch(
                nextHistoryOrdinal(),
                request = request,
                admission = record,
                reservations = listOf(candidate.reservation),
                ledgerTransactions = listOf(candidate.reserveTransaction),
            ),
        )
    }

    fun appendRejection(request: AdmissionRequestRecord) {
        if (book.historyStore == null) return
        appendHistory(TradingHistoryBatch(nextHistoryOrdinal(), request = request))
    }

    fun recordCompletion(completion: TradingCompletion) {
        if (book.historyStore == null) return
        book.mutate {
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

    fun prepareCapacity() {
        if (book.historyStore == null) return
        try {
            book.drainHistory()
            if (book.historyFull) {
                val target = book.oldestStagedOrdinal
                val durable = book.historyStore.awaitDurable(target)
                check(durable in target..book.lastHistoryOrdinal) { "invalid history capacity acknowledgement" }
                book.drainHistory()
                check(!book.historyFull) { "history staging did not drain" }
            }
        } catch (failure: Throwable) {
            book.block()
            throw failure
        }
    }

    fun flush() {
        book.checkUsable()
        val store = book.historyStore ?: return
        try {
            val durable = store.flush()
            check(durable == book.lastHistoryOrdinal) { "history flush did not acknowledge all appends" }
            book.drainHistory()
        } catch (failure: Throwable) {
            book.block()
            throw failure
        }
    }

    private fun nextHistoryOrdinal(): Long = Math.addExact(book.lastHistoryOrdinal, 1L)

    private fun appendHistory(batch: TradingHistoryBatch) {
        val store = book.historyStore ?: return
        try {
            check(batch.ordinal == Math.addExact(book.lastHistoryOrdinal, 1L))
            batch.admission?.let { record ->
                val order = record.candidate.order
                check(book.retainedAdmission(order.marketId, order.orderId) === record) { "history admission is not the live original" }
            }
            batch.completion?.let { completion ->
                val original = completion.admission
                val order = original.candidate.order
                check(book.retainedAdmission(order.marketId, order.orderId) === original) { "history completion is not the live original" }
            }
            val reservationSequences =
                batch.reservations.map { reservation ->
                    checkNotNull(book.retainedAdmission(reservation.marketId, reservation.orderId)) {
                        "history reservation has no live original"
                    }.sequence
                }
            store.appendPrepared(PreparedTradingHistoryBatch(store, batch, reservationSequences))
            book.stageHistory(batch)
            book.drainHistory()
        } catch (failure: Throwable) {
            book.block()
            throw failure
        }
    }
}
