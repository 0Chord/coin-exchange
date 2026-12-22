package com.exchange.core.settlement

import com.exchange.core.common.Amount
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.settlement.OrderFillSettlementPlan

internal fun balanceKeyOf(reservation: OrderReservation) = TradingBalanceKey(reservation.userId, reservation.assetId)

internal fun balanceAt(
    balances: Map<TradingBalanceKey, Balance>,
    key: TradingBalanceKey,
) = balances[key] ?: Balance(key.userId, key.assetId, Amount.ZERO, Amount.ZERO)

internal fun applySettlementHold(
    balance: Balance,
    plan: OrderFillSettlementPlan,
): Balance {
    val consumed = balance.consumeHold(plan.holdAmountToConsume)
    return if (plan.holdAmountToRelease.isZero()) consumed else consumed.release(plan.holdAmountToRelease)
}
