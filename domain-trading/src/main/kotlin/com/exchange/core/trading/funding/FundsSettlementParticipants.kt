package com.exchange.core.trading.funding

import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.settlement.OrderSettlementCandidate
import com.exchange.core.trading.funding.state.BoundedLiveOrder
import com.exchange.core.trading.funding.state.BoundedMarketProgress
import com.exchange.core.trading.funding.state.BoundedTradingData
import com.exchange.core.trading.funding.state.FundingSession
import com.exchange.core.trading.funding.state.requireFundsOriginal
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.LiveOrderPhase

internal class FundsSettlementParticipants(
    private val session: FundingSession,
) {
    fun resolve(
        result: MatchingResultEnvelope,
        current: BoundedTradingData,
        progress: BoundedMarketProgress,
    ): List<BoundedLiveOrder> {
        val configuration = checkNotNull(session.dispatchConfiguration)
        val taker = requireNotNull(progress.pending.firstOrNull()) { "result has no pending financial order" }
        require(
            taker.admissionSequence == result.input.admissionSequence &&
                taker.marketAdmissionSequence == result.input.marketAdmissionSequence,
        )
        return result.effects.mapIndexed { index, effect ->
            val admissionSequence = effect.origin.admissionSequence
            val live = requireNotNull(current.liveBySequence[admissionSequence]) { "unknown financial order" }
            require(
                (index == 0 && live === taker && live.phase == LiveOrderPhase.PENDING) ||
                    (index > 0 && live.phase == LiveOrderPhase.RESTING),
            ) { "financial order phase differs" }
            requireFundsOriginal(effect.origin, live)
            if (configuration.inputContractVersion == 2) {
                require(session.approvalInputs[admissionSequence] == effect.origin)
            }
            require(effect.beforeQuantity == live.reservation.remainingQuantity) { "financial quantity differs" }
            live
        }
    }

    fun validateChanges(
        result: MatchingResultEnvelope,
        settlement: OrderSettlementCandidate,
        participants: List<BoundedLiveOrder>,
        directSingleFill: Boolean,
    ) {
        val reservationChanges = settlement.reservationChanges
        val changesByOrder =
            when {
                directSingleFill -> null
                reservationChanges.isEmpty() -> emptyMap()
                else -> reservationChanges.associateBy { it.next.orderId }
            }
        if (directSingleFill) check(reservationChanges.size == participants.size)
        for ((index, effect) in result.effects.withIndex()) {
            val currentReservation = participants[index].reservation
            val after =
                if (changesByOrder == null) {
                    val change = reservationChanges[1 - index]
                    check(change.previous === currentReservation)
                    change.next
                } else {
                    changesByOrder[effect.orderId]?.next ?: currentReservation
                }
            require(after.remainingQuantity == effect.afterQuantity)
            when (effect.disposition) {
                MatchingOrderDisposition.RESTING -> {
                    require(after.status == OrderReservationStatus.ACTIVE)
                }

                MatchingOrderDisposition.TERMINAL -> {
                    require(after.status == OrderReservationStatus.SETTLED)
                }

                MatchingOrderDisposition.NOT_EXECUTED -> {
                    require(after.status == OrderReservationStatus.RELEASED)
                }

                MatchingOrderDisposition.CANCELLED, MatchingOrderDisposition.EXPIRED -> {
                    error("resting order release effect in a submit result")
                }

                MatchingOrderDisposition.MARKET_TERMINATED,
                MatchingOrderDisposition.IOC_TERMINATED,
                MatchingOrderDisposition.FOK_TERMINATED,
                -> {
                    require(
                        after.status == OrderReservationStatus.SETTLED || after.status == OrderReservationStatus.RELEASED,
                    )
                }
            }
        }
    }
}
