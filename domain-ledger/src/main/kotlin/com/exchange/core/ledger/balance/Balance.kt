package com.exchange.core.ledger.balance

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

/** 한 사용자의 자산별 잔고. 예약과 반환은 사용 가능액과 동결액의 합을 보존한다. */
data class Balance(
    val userId: UserId,
    val assetId: AssetId,
    val available: Amount,
    val hold: Amount,
) {
    fun reserve(amount: Amount): Balance {
        if (available < amount) throw InsufficientBalanceException(userId, assetId, available, amount)
        return copy(
            available = Amount(Math.subtractExact(available.value, amount.value)),
            hold = Amount(Math.addExact(hold.value, amount.value)),
        )
    }

    /** 취소하거나 더 유리한 가격에 체결해 남은 예약액을 돌려준다. */
    fun release(amount: Amount): Balance {
        val remainingHold = holdAfterDeduction(amount)
        return copy(
            available = Amount(Math.addExact(available.value, amount.value)),
            hold = remainingHold,
        )
    }

    /** 체결에 쓴 금액만 차감한다. 상대 자산은 그 자산의 잔고에 지급한다. */
    fun consumeHold(amount: Amount): Balance = copy(hold = holdAfterDeduction(amount))

    fun credit(amount: Amount): Balance = copy(available = Amount(Math.addExact(available.value, amount.value)))

    private fun holdAfterDeduction(amount: Amount): Amount {
        if (hold < amount) throw InsufficientHoldException(userId, assetId, hold, amount)
        return Amount(Math.subtractExact(hold.value, amount.value))
    }
}
