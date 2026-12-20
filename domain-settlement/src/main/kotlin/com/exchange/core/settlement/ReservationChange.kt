package com.exchange.core.settlement

import com.exchange.core.order.reservation.OrderReservation

data class ReservationChange(
    val previous: OrderReservation,
    val next: OrderReservation,
)
