package com.exchange.core.trading.runtime

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint
import com.exchange.core.trading.history.checkpoint.requireSameAdmission
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey

internal class AdmissionCheckpoint(
    private val book: AdmissionBook,
) {
    fun validate(checkpoint: TradingCheckpoint) {
        book.requireEmptyForRestore()
        val store = checkNotNull(book.historyStore) { "live checkpoint requires exact durable history" }
        require(checkpoint.historyOrdinal >= 0 && checkpoint.lastAdmissionSequence in 0..checkpoint.historyOrdinal) {
            "invalid checkpoint admission or history sequence"
        }
        check(store.durableOrdinal == checkpoint.historyOrdinal) { "checkpoint and restored history ordinals differ" }
        check(store.flush() == checkpoint.historyOrdinal) { "restored history has unacknowledged transitions beyond checkpoint" }
        val watermarks = store.recoveryWatermarks()
        require(checkpoint.lastAdmissionSequence == watermarks.lastAdmissionSequence) {
            "checkpoint admission sequence differs from restored history"
        }
        val marketSequences = checkpoint.matching.markets.associate { it.marketId to it.lastEngineSequence }
        require(marketSequences == watermarks.lastEngineSequences) {
            "checkpoint market sequences differ from restored history"
        }
        val historicalBalances = hashMapOf<TradingBalanceKey, Balance>()
        for (balance in store.recoveryBalances()) {
            val key = TradingBalanceKey(balance.userId, balance.assetId)
            require(historicalBalances.put(key, balance) == null) { "duplicate restored history balance" }
        }
        val balanceKeys = hashSetOf<TradingBalanceKey>()
        for (balance in checkpoint.balances) {
            val key = TradingBalanceKey(balance.userId, balance.assetId)
            require(balanceKeys.add(key)) { "duplicate checkpoint balance" }
            require(balance == historicalBalances.remove(key)) { "checkpoint balance differs from restored ledger" }
        }
        require(historicalBalances.isEmpty()) { "checkpoint is missing balances from restored ledger" }
        require(checkpoint.usedBalances.size == checkpoint.usedBalances.toSet().size) { "duplicate checkpoint used balance" }
        require(checkpoint.usedBalances.toSet() == balanceKeys) { "checkpoint used balances must match all touched balances" }
        val sequenceKeys = hashSetOf<Long>()
        val orderKeys = hashSetOf<TradingOrderKey>()
        var previousSequence = 0L
        for (record in checkpoint.admissions) {
            require(record.sequence in 1..checkpoint.lastAdmissionSequence && sequenceKeys.add(record.sequence)) {
                "invalid or duplicate checkpoint admission sequence"
            }
            require(record.sequence > previousSequence) { "checkpoint admissions are not ordered" }
            previousSequence = record.sequence
            record.candidate.validate()
            val order = record.candidate.order
            require(orderKeys.add(TradingOrderKey(order.marketId, order.orderId))) { "duplicate checkpoint order" }
            val historical = checkNotNull(store.findAdmission(record.sequence)) { "checkpoint admission is absent from history" }
            requireSameAdmission(record, historical)
            val indexed = checkNotNull(store.findAdmission(order.marketId, order.orderId)) { "checkpoint order index is absent" }
            requireSameAdmission(record, indexed)
        }
        val historicalReservations = hashMapOf<TradingOrderKey, OrderReservation>()
        for (reservation in store.recoveryReservations()) {
            require(reservation.status == OrderReservationStatus.ACTIVE) { "restored history reservation is not active" }
            val key = TradingOrderKey(reservation.marketId, reservation.orderId)
            require(historicalReservations.put(key, reservation) == null) { "duplicate restored history reservation" }
        }
        val reservationKeys = hashSetOf<TradingOrderKey>()
        for (reservation in checkpoint.reservations) {
            require(reservation.status == OrderReservationStatus.ACTIVE) { "checkpoint reservation is not active" }
            val key = TradingOrderKey(reservation.marketId, reservation.orderId)
            require(reservationKeys.add(key)) { "duplicate checkpoint reservation" }
            require(reservation == historicalReservations.remove(key)) { "checkpoint reservation differs from latest restored history" }
        }
        require(historicalReservations.isEmpty()) { "checkpoint is missing active reservations from restored history" }
        require(orderKeys == reservationKeys) { "checkpoint admissions and reservations differ" }
        var lastPending = 0L
        for (sequence in checkpoint.pendingAdmissionSequences) {
            require(sequence > lastPending && sequence in sequenceKeys) { "invalid checkpoint pending order sequence" }
            require(store.findCompletion(sequence) == null) { "checkpoint pending order is already completed in history" }
            lastPending = sequence
        }
    }
}
