package com.exchange.core.trading.runtime

import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.Side
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryValues
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint
import com.exchange.core.trading.history.checkpoint.requireSameAdmission
import com.exchange.core.trading.history.checkpoint.requireSameCompletion
import com.exchange.core.trading.request.LiveOrderPhase
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.settlement.OrderSettlementCalculator

internal class TradingCheckpointValidation(
    private val settlementCalculator: OrderSettlementCalculator,
) {
    fun validateCheckpoint(
        admission: OrderAdmissionState,
        checkpoint: TradingCheckpoint,
    ): Map<Long, TradingCompletion> {
        val records = checkpoint.admissions.associateBy { it.sequence }
        val orderRecords = checkpoint.admissions.associateBy { it.candidate.order.marketId to it.candidate.order.orderId }
        val reservations = checkpoint.reservations.associateBy { it.marketId to it.orderId }
        val pending = checkpoint.pendingAdmissionSequences.toHashSet()
        val restoredCompletions = linkedMapOf<Long, TradingCompletion>()
        val markets = linkedMapOf<MarketId, MarketDefinition>()
        val expectedHold = hashMapOf<TradingBalanceKey, Long>()
        for (record in checkpoint.admissions) {
            val candidate = record.candidate
            val previousMarket = markets.putIfAbsent(candidate.market.marketId, candidate.market)
            require(previousMarket == null || previousMarket == candidate.market) { "checkpoint market definitions differ" }
            val reservation = reservations.getValue(candidate.order.marketId to candidate.order.orderId)
            validateAdmittedReservation(record, reservation)
            settlementCalculator.validateReservation(candidate.market, reservation)
            if (record.sequence in pending) {
                require(reservation == candidate.reservation) { "checkpoint pending reservation differs from admission" }
            }
            val balanceKey = TradingBalanceKey(reservation.userId, reservation.assetId)
            expectedHold[balanceKey] = Math.addExact(expectedHold[balanceKey] ?: 0L, reservation.remainingAmount.value)
        }
        for (balance in checkpoint.balances) {
            val key = TradingBalanceKey(balance.userId, balance.assetId)
            require(balance.hold.value == (expectedHold.remove(key) ?: 0L)) { "checkpoint hold does not match active reservations" }
        }
        require(expectedHold.isEmpty()) { "checkpoint reservation balance is missing" }
        for (completion in checkpoint.completions) {
            val record = requireNotNull(records[completion.admission.sequence]) { "checkpoint completion has no live admission" }
            require(record.sequence !in pending) { "checkpoint order is both pending and complete" }
            requireSameAdmission(record, completion.admission)
            val historical = checkNotNull(admission.completion(record.sequence)) { "checkpoint completion is absent from history" }
            requireSameCompletion(completion, historical)
            val canonical =
                TradingHistoryValues.completion(
                    record,
                    completion.executionId,
                    completion.occurredAt,
                    completion.matchingResult,
                    completion.settlement,
                )
            require(restoredCompletions.put(record.sequence, canonical) == null) { "duplicate checkpoint completion" }
        }
        require(restoredCompletions.keys + pending == records.keys) { "checkpoint admission has no execution status" }
        val resting = hashSetOf<Long>()
        for (market in checkpoint.matching.markets) {
            val lastAtPrice = hashMapOf<Pair<Side, Price>, Long>()
            for (order in market.orders) {
                val record = requireNotNull(orderRecords[market.marketId to order.orderId]) { "checkpoint book order has no admission" }
                require(
                    record.sequence in restoredCompletions && resting.add(record.sequence),
                ) { "checkpoint book order is not a distinct maker" }
                val reservation = reservations.getValue(market.marketId to order.orderId)
                require(
                    order.userId == reservation.userId && order.side == reservation.side && order.price == reservation.limitPrice &&
                        order.originalQuantity == reservation.initialQuantity && order.remainingQuantity == reservation.remainingQuantity,
                ) { "checkpoint book and reservation differ" }
                val key = order.side to order.price
                require(record.sequence > (lastAtPrice[key] ?: 0L)) { "checkpoint book FIFO differs from admission order" }
                lastAtPrice[key] = record.sequence
            }
            val firstPending =
                checkpoint.admissions.firstOrNull {
                    it.sequence in pending && it.candidate.order.marketId == market.marketId
                }
            require(
                firstPending == null ||
                    restoredCompletions.values.none {
                        it.admission.candidate.order.marketId == market.marketId && it.admission.sequence > firstPending.sequence
                    },
            ) { "checkpoint pending order precedes a completed order in its market" }
        }
        require(resting == restoredCompletions.keys) { "checkpoint active completions and resting orders differ" }
        return restoredCompletions
    }

    fun validateRecoveryRelationship(
        financial: BoundedFundingRecoveryState,
        matching: MatchingCheckpoint,
    ) {
        val markets = financial.markets.associateBy { it.marketId }
        val liveByOrder = financial.liveOrders.associateBy { it.order.marketId to it.order.orderId }
        val restingSequences = hashSetOf<Long>()
        for (market in matching.markets) {
            val progress = requireNotNull(markets[market.marketId])
            require(progress.executedThrough > 0 && market.lastEngineSequence >= progress.executedThrough)
            val pricePriority = hashMapOf<Pair<Side, Price>, Long>()
            for (bookOrder in market.orders) {
                val order = requireNotNull(liveByOrder[market.marketId to bookOrder.orderId])
                require(order.phase == LiveOrderPhase.RESTING && restingSequences.add(order.admissionSequence))
                require(
                    bookOrder.userId == order.order.userId && bookOrder.side == order.order.side &&
                        bookOrder.price == order.order.price,
                )
                require(
                    bookOrder.originalQuantity == order.order.quantity &&
                        bookOrder.remainingQuantity == order.reservation.remainingQuantity,
                )
                val key = bookOrder.side to bookOrder.price
                require(order.marketAdmissionSequence > (pricePriority[key] ?: 0L)) { "recovery maker FIFO differs" }
                pricePriority[key] = order.marketAdmissionSequence
            }
        }
        require(matching.markets.map { it.marketId }.toSet() == markets.filterValues { it.executedThrough > 0 }.keys)
        require(
            restingSequences ==
                financial.liveOrders
                    .filter { it.phase == LiveOrderPhase.RESTING }
                    .map { it.admissionSequence }
                    .toSet(),
        )
    }
}
