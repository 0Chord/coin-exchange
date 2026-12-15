package com.exchange.core.trading.settlement

import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.admission.OrderAdmissionInput
import java.util.Collections

/** 전체 계산을 마쳤지만 실제 잔고·예약·원장에는 반영하지 않은 한 주문의 정산 후보. */
class OrderSettlementCandidate private constructor(
    val order: OrderAdmissionInput,
    val market: MarketDefinition,
    val settlements: List<FillSettlement>,
    val balanceChanges: List<BalanceChange>,
    val reservationChanges: List<ReservationChange>,
    private val compactHistory: Boolean,
) {
    internal constructor(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        settlements: List<FillSettlement>,
        balanceChanges: List<BalanceChange>,
        reservationChanges: List<ReservationChange>,
    ) : this(
        order,
        market,
        java.util.List.copyOf(settlements),
        java.util.List.copyOf(balanceChanges),
        java.util.List.copyOf(reservationChanges),
        false,
    )

    /** 완료 이력의 과거 잔고만 숫자로 보관한다. 이미 공유하는 체결·예약·원장은 그대로 유지한다. */
    internal fun compactForHistory(): OrderSettlementCandidate {
        if (compactHistory || balanceChanges.isEmpty()) return this
        return OrderSettlementCandidate(
            order,
            market,
            settlements,
            Collections.unmodifiableList(CompactSettlementBalanceHistory(balanceChanges)),
            reservationChanges,
            true,
        )
    }
}
