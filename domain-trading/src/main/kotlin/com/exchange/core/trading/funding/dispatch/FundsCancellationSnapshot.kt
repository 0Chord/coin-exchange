package com.exchange.core.trading.funding.dispatch

import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

/** 미완료 취소만 대상의 종료 근거를 보호한다. 완료 이력을 무한 보관하지 않는다. */
data class FundsCancellationSnapshot(
    val input: FundsOrderDispatch,
    val terminalReservation: OrderReservation? = null,
    val terminalResultSequence: Long? = null,
    val terminalEngineSequence: Long? = null,
) {
    val terminalStatus get() = terminalReservation?.status

    // 종료 전에 완료 기록의 최대 공간도 확보한다. 실제 잔량 변화에 따라 예산을 줄이지 않는다.
    val canonicalBytes: Long get() = Math.addExact(input.dispatchCanonicalBytes, input.activeCanonicalBytes + 128L)
}
