package com.exchange.core.trading.admission

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation

/** 공통 금액 관계를 검사한다. 원장이 있는 호출자는 원장 항목 표현도 별도로 검증한다. */
internal fun validateAdmissionTransition(
    order: OrderAdmissionInput,
    market: MarketDefinition,
    feePolicySnapshot: TradingFeePolicySnapshot,
    reservation: OrderReservation,
    balanceUserId: UserId,
    balanceAssetId: AssetId,
    previousAvailable: Long,
    previousHold: Long,
    nextAvailable: Long,
    nextHold: Long,
    allowedImmediateLimit: TimeInForce? = null,
): AssetId {
    if (order.orderType == OrderType.LIMIT) {
        require(order.timeInForce == TimeInForce.GTC || order.timeInForce == allowedImmediateLimit)
        market.requireInitialLimit(requireNotNull(order.price), requireNotNull(order.quantity))
    } else {
        require(order.timeInForce == TimeInForce.IOC && market.supportsMarketOrders())
        order.quantity?.let(market::requireEntryQuantity)
        order.quoteBudget?.let(market::requireInitialBudget)
    }
    val expectedAssetId = order.side.reservationAsset(market)
    require(order.marketId == market.marketId && order.matchesReservation(reservation))
    require(balanceUserId == order.userId && balanceAssetId == expectedAssetId)
    require(reservation.assetId == expectedAssetId && reservation.remainingQuantity == order.quantity)
    require(reservation.feePolicySnapshot == feePolicySnapshot)
    require(reservation.status == OrderReservationStatus.ACTIVE && reservation.releasedAmount == null)
    require(reservation.reservedAmount == reservation.remainingAmount)
    require(reservation.initialFeeReserveAmount == reservation.remainingFeeReserveAmount)
    require(reservation.feeRemainder == FeeRemainder.ZERO)
    if (order.side == Side.SELL) {
        require(reservation.reservedAmount.value == requireNotNull(order.quantity).value)
        require(reservation.initialFeeReserveAmount == Amount.ZERO)
    }
    val amount = reservation.reservedAmount
    require(nextAvailable == Math.subtractExact(previousAvailable, amount.value))
    require(nextHold == Math.addExact(previousHold, amount.value))
    return expectedAssetId
}
