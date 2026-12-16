package com.exchange.core.settlement

import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderAdmissionInput
import java.util.Collections

/** 전체 계산을 마쳤지만 실제 잔고·예약·원장에는 반영하지 않은 한 주문의 정산 후보. */
class OrderSettlementCandidate private constructor(
    val order: OrderAdmissionInput,
    val market: MarketDefinition,
    val settlements: List<FillSettlement>,
    val balanceChanges: List<BalanceChange>,
    val reservationChanges: List<ReservationChange>,
    val singleFillProof: SingleFillProof?,
    private val compactHistory: Boolean,
) {
    internal constructor(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        settlements: List<FillSettlement>,
        balanceChanges: List<BalanceChange>,
        reservationChanges: List<ReservationChange>,
        singleFillProof: SingleFillProof? = null,
    ) : this(
        order,
        market,
        java.util.List.copyOf(settlements),
        java.util.List.copyOf(balanceChanges),
        java.util.List.copyOf(reservationChanges),
        singleFillProof,
        false,
    )

    /** 완료 이력의 과거 잔고만 숫자로 보관한다. 이미 공유하는 체결·예약·원장은 그대로 유지한다. */
    fun compactForHistory(): OrderSettlementCandidate {
        if (compactHistory || balanceChanges.isEmpty()) return this
        return OrderSettlementCandidate(
            order,
            market,
            settlements,
            Collections.unmodifiableList(CompactSettlementBalanceHistory(balanceChanges)),
            reservationChanges,
            singleFillProof,
            true,
        )
    }

    companion object {
        fun restoreForHistory(
            order: OrderAdmissionInput,
            market: MarketDefinition,
            settlements: List<FillSettlement>,
            balanceChanges: List<BalanceChange>,
            reservationChanges: List<ReservationChange>,
        ): OrderSettlementCandidate {
            require(order.marketId == market.marketId)
            for (change in balanceChanges) {
                require(change.previous.userId == change.next.userId && change.previous.assetId == change.next.assetId)
            }
            for (change in reservationChanges) {
                require(change.previous.marketId == change.next.marketId && change.previous.orderId == change.next.orderId)
            }
            for (settlement in settlements) {
                require(settlement.execution.marketId == market.marketId)
                require(settlement.transaction.ledgerTransactionId == settlement.execution.ledgerTransactionId)
                require(settlement.transaction.occurredAt == settlement.execution.occurredAt)
                require(settlement.makerPlan.updatedReservation.orderId == settlement.execution.makerOrderId)
                require(settlement.takerPlan.updatedReservation.orderId == settlement.execution.takerOrderId)
            }
            return OrderSettlementCandidate(order, market, settlements, balanceChanges, reservationChanges).compactForHistory()
        }
    }
}
