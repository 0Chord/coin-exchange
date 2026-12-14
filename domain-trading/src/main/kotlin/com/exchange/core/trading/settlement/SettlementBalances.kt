package com.exchange.core.trading.settlement

import com.exchange.core.common.Amount
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementPlan
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey

internal fun OrderReservation.orderKey() = TradingOrderKey(marketId, orderId)

internal fun OrderReservation.balanceKey() = TradingBalanceKey(userId, assetId)

internal fun balanceAt(
    balances: Map<TradingBalanceKey, Balance>,
    key: TradingBalanceKey,
) = balances[key] ?: Balance(key.userId, key.assetId, Amount.ZERO, Amount.ZERO)

internal fun Balance.applySettlementHold(plan: OrderFillSettlementPlan): Balance {
    val consumed = consumeHold(plan.holdAmountToConsume)
    return if (plan.holdAmountToRelease.isZero()) consumed else consumed.release(plan.holdAmountToRelease)
}
