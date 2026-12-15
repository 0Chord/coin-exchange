package com.exchange.core.trading.settlement

import com.exchange.core.order.reservation.OrderReservation

data class ReservationChange(
    val previous: OrderReservation,
    val next: OrderReservation,
)
