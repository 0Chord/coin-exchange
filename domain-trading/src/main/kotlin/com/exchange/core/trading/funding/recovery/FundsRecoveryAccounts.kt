package com.exchange.core.trading.funding.recovery

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.reservation.OrderReservation
import java.util.Collections

/** 잔고와 활성 예약은 금융 소유자의 콜백 한 번에서 조회한다. */
class FundsRecoveryAccounts internal constructor(
    balances: List<Balance>,
    reservations: List<OrderReservation>,
    val nextOffset: Int?,
) {
    val balances: List<Balance> = Collections.unmodifiableList(balances)
    val reservations: List<OrderReservation> = Collections.unmodifiableList(reservations)
}
