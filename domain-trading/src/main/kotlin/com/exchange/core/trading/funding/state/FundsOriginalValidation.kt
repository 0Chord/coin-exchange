package com.exchange.core.trading.funding.state

import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.history.checkpoint.TradingLiveOrderSnapshot
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

/** 실시간 적용과 복원에서 같은 로컬 최초 승인 관계를 검사한다. 현재 잔량은 호출자가 대조한다. */
internal fun requireFundsOriginal(
    origin: FundsOrderDispatch,
    live: TradingLiveOrderSnapshot,
) = requireFundsOriginal(origin, live.order, live.admissionSequence, live.marketAdmissionSequence, live.reservation)

internal fun requireFundsOriginal(
    origin: FundsOrderDispatch,
    live: BoundedLiveOrder,
) = requireFundsOriginal(origin, live.order, live.admissionSequence, live.marketAdmissionSequence, live.reservation)

private fun requireFundsOriginal(
    origin: FundsOrderDispatch,
    order: OrderAdmissionInput,
    admissionSequence: Long,
    marketAdmissionSequence: Long,
    current: OrderReservation,
) {
    require(
        origin.order == order && origin.admissionSequence == admissionSequence &&
            origin.marketAdmissionSequence == marketAdmissionSequence &&
            origin.dispatchSequence >= marketAdmissionSequence && !origin.isCancellation,
    ) { "matching origin differs from local financial approval" }
    val initial = origin.reservation
    require(current.reservedAmount == initial.reservedAmount && current.initialFeeReserveAmount == initial.initialFeeReserveAmount)
    require(current.assetId == initial.assetId && current.feePolicySnapshot == initial.feePolicySnapshot)
}
