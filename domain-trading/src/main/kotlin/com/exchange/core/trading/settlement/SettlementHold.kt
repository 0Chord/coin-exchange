package com.exchange.core.trading.settlement

import com.exchange.core.common.Amount
import com.exchange.core.ledger.balance.Balance

/** 한 계좌의 같은 자산을 여러 주문이 공유해도 이번 정산에 참여하지 않는 예약금은 남겨 둔다. */
internal class SettlementHold {
    private var outstanding = 0L
    private var unrelated = 0L

    fun include(amount: Amount) {
        outstanding = Math.addExact(outstanding, amount.value)
    }

    fun checkCoverage(balance: Balance) {
        require(balance.hold.value >= outstanding) { "settlement reservations exceed current hold" }
        unrelated = balance.hold.value - outstanding
    }

    fun reduce(
        amount: Amount,
        next: Balance,
    ) {
        outstanding = Math.subtractExact(outstanding, amount.value)
        require(next.hold.value == Math.addExact(outstanding, unrelated)) { "settlement must preserve unrelated hold" }
    }
}
