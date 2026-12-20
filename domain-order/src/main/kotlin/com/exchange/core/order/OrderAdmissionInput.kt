package com.exchange.core.order

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.reservation.OrderReservation

/** 접수 후보를 계산할 주문 원본. 접수 여부나 처리 순서는 포함하지 않는다. */
data class OrderAdmissionInput(
    val marketId: MarketId,
    val orderId: OrderId,
    val userId: UserId,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val price: Price?,
    val quantity: Quantity?,
    val quoteBudget: Amount? = null,
    val expiresAtEpochMillis: Long? = null,
) {
    init {
        require((timeInForce == TimeInForce.GTD) == (expiresAtEpochMillis != null)) { "GTD expiration differs from order policy" }
        require(expiresAtEpochMillis == null || orderType == OrderType.LIMIT) { "GTD requires a limit order" }
    }

    fun canRest(): Boolean = orderType == OrderType.LIMIT && (timeInForce == TimeInForce.GTC || timeInForce == TimeInForce.GTD)

    fun matchesReservation(reservation: OrderReservation): Boolean =
        reservation.marketId == marketId && reservation.orderId == orderId && reservation.userId == userId &&
            reservation.orderType == orderType && reservation.side == side && reservation.limitPrice == price &&
            reservation.initialQuantity == quantity && reservation.quoteBudget == quoteBudget
}
