package com.exchange.core.trading.runtime

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.TradingOrderKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint

internal class AdmissionOrderIndex(
    releaseDurableSegments: Boolean,
) {
    private val records: MutableMap<TradingOrderKey, AdmissionRecord> = linkedMapOf()
    private val recordsBySequence = AdmissionSequenceIndex(releaseDurableSegments = releaseDurableSegments)
    private val terminalOrdinals: MutableMap<TradingOrderKey, Long> = hashMapOf()
    private val pendingByMarket: MutableMap<MarketId, ArrayDeque<AdmissionRecord>> = linkedMapOf()
    private val currentReservations: MutableMap<TradingOrderKey, OrderReservation> = linkedMapOf()

    val recordCount: Int get() = records.size
    val reservationCount: Int get() = currentReservations.size
    val activeCount: Int get() = currentReservations.values.count { it.status == OrderReservationStatus.ACTIVE }
    val pendingCount: Int get() = pendingByMarket.values.sumOf { it.size }

    fun isEmpty(): Boolean = records.isEmpty() && currentReservations.isEmpty() && pendingByMarket.isEmpty()

    operator fun get(key: TradingOrderKey): AdmissionRecord? = records[key]

    operator fun get(sequence: Long): AdmissionRecord? = recordsBySequence[sequence]

    fun hasReservation(
        userId: UserId,
        assetId: AssetId,
    ): Boolean = records.values.any { it.candidate.order.userId == userId && it.candidate.reservation.assetId == assetId }

    fun reservation(key: TradingOrderKey): OrderReservation = checkNotNull(currentReservations[key]) { "현재 예약이 없습니다" }

    fun reservations(): List<OrderReservation> = java.util.List.copyOf(currentReservations.values)

    fun pendingOrders(marketId: MarketId): List<AdmissionRecord> = java.util.List.copyOf(pendingByMarket[marketId].orEmpty())

    fun allPending(): List<AdmissionRecord> = java.util.List.copyOf(pendingByMarket.values.flatMap { it }.sortedBy { it.sequence })

    fun firstPending(marketId: MarketId): AdmissionRecord? = pendingByMarket[marketId]?.firstOrNull()

    fun add(record: AdmissionRecord) {
        val orderKey = indexAdmission(record, pending = true)
        currentReservations[orderKey] = record.candidate.reservation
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

    fun completePending(record: AdmissionRecord) {
        val pending = checkNotNull(pendingByMarket[record.candidate.order.marketId])
        check(pending.first() === record) { "처리할 접수 순서가 다릅니다" }
        pending.removeFirst()
    }

    fun updateReservation(reservation: OrderReservation) {
        currentReservations[TradingOrderKey(reservation.marketId, reservation.orderId)] = reservation
    }

    fun checkpointAdmissions(): List<AdmissionRecord> {
        check(currentReservations.values.all { it.status == OrderReservationStatus.ACTIVE }) { "checkpoint retained terminal state" }
        return records.values.sortedBy { it.sequence }
    }

    fun pendingSequences(): List<Long> =
        pendingByMarket.values
            .flatMap { it }
            .map { it.sequence }
            .sorted()

    fun restore(checkpoint: TradingCheckpoint) {
        val pending = checkpoint.pendingAdmissionSequences.toHashSet()
        for (record in checkpoint.admissions) {
            indexAdmission(record, pending = record.sequence in pending)
        }
        for (reservation in checkpoint.reservations) updateReservation(reservation)
    }

    fun markTerminal(batch: TradingHistoryBatch) {
        for (reservation in batch.reservations) {
            if (reservation.status != OrderReservationStatus.ACTIVE) {
                terminalOrdinals[TradingOrderKey(reservation.marketId, reservation.orderId)] = batch.ordinal
            }
        }
    }

    fun evictTerminal(
        batch: TradingHistoryBatch,
        durableOrdinal: Long,
    ) {
        for (reservation in batch.reservations) {
            if (reservation.status == OrderReservationStatus.ACTIVE) continue
            val key = TradingOrderKey(reservation.marketId, reservation.orderId)
            val record = records[key] ?: continue
            if (currentReservations[key]?.status == OrderReservationStatus.ACTIVE) continue
            if ((terminalOrdinals[key] ?: Long.MAX_VALUE) > durableOrdinal) continue
            records.remove(key)
            currentReservations.remove(key)
            terminalOrdinals.remove(key)
            recordsBySequence.remove(record.sequence)
        }
    }
}
