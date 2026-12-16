package com.exchange.core.settlement

import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.balance.TradingBalanceKey
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.reservation.OrderReservation

object SettlementRelease {
    fun unexecuted(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        reservation: OrderReservation,
        balance: Balance,
    ): OrderSettlementCandidate {
        require(
            reservation.remainingQuantity == reservation.initialQuantity && reservation.remainingAmount == reservation.reservedAmount,
        )
        return release(order, market, reservation, balance)
    }

    fun resting(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        reservation: OrderReservation,
        balance: Balance,
    ): OrderSettlementCandidate {
        require(order.canRest())
        return release(order, market, reservation, balance)
    }

    private fun release(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        reservation: OrderReservation,
        balance: Balance,
    ): OrderSettlementCandidate {
        require(order.marketId == market.marketId && order.matchesReservation(reservation))
        require(balance.userId == reservation.userId && balance.assetId == reservation.assetId)
        require(reservation.assetId == order.side.reservationAsset(market))
        val released = reservation.release()
        val nextBalance = balance.release(reservation.remainingAmount)
        return OrderSettlementCandidate(
            order,
            market,
            emptyList(),
            java.util.List.of(BalanceChange(balance, nextBalance)),
            java.util.List.of(ReservationChange(reservation, released)),
        )
    }

    /** 체결과 잔량 반환을 하나의 변경으로 합쳐 반영 전의 잔고와 예약을 그대로 보존한다. */
    fun remainder(
        settlement: OrderSettlementCandidate,
        original: OrderReservation,
        balances: Map<TradingBalanceKey, Balance>,
    ): OrderSettlementCandidate {
        require(!settlement.order.canRest() && settlement.order.matchesReservation(original))
        val change = settlement.reservationChanges.singleOrNull { it.next.orderId == original.orderId }
        require(change == null || change.previous === original)
        val afterFills = change?.next ?: original
        val released = afterFills.release()
        val key = TradingBalanceKey(afterFills.userId, afterFills.assetId)
        val balanceChange =
            settlement.balanceChanges.singleOrNull {
                it.next.userId == key.userId && it.next.assetId == key.assetId
            }
        val previousBalance = balanceChange?.previous ?: requireNotNull(balances[key])
        require(previousBalance.userId == key.userId && previousBalance.assetId == key.assetId)
        val balanceAfterFills = balanceChange?.next ?: previousBalance
        val releasedBalance = balanceAfterFills.release(afterFills.remainingAmount)
        return OrderSettlementCandidate(
            settlement.order,
            settlement.market,
            settlement.settlements,
            withRelease(settlement.balanceChanges, BalanceChange(previousBalance, releasedBalance)) {
                it.next.userId == key.userId && it.next.assetId == key.assetId
            },
            withRelease(settlement.reservationChanges, ReservationChange(original, released)) {
                it.next.orderId == original.orderId
            },
            settlement.singleFillProof,
        )
    }

    private inline fun <T : Any> withRelease(
        original: List<T>,
        release: T,
        replaced: (T) -> Boolean,
    ): List<T> {
        if (original.isEmpty()) return java.util.List.of(release)
        val changes = original.filterNotTo(ArrayList(original.size + 1), replaced)
        changes.add(release)
        return changes
    }
}
