package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId

/** 알 수 없는 상태나 음수도 대사 보고서에 남겨야 하므로 읽은 원본을 보존한다. */
data class ReservationHold(
    val marketId: String,
    val orderId: String,
    val userId: UserId,
    val assetId: AssetId,
    val status: String,
    val remainingAmount: Long,
) {
    internal fun active(): Boolean = status == "ACTIVE"

    internal fun validationProblem(): ReconciliationDifference? {
        val valid =
            when (status) {
                "ACTIVE" -> remainingAmount > 0
                "SETTLED", "RELEASED" -> remainingAmount == 0L
                else -> false
            }
        if (valid) return null
        return ReconciliationDifference(
            ReconciliationItem.INVALID_RECORD,
            userId,
            assetId,
            source = "$marketId/$orderId",
            reason = "예약 상태와 남은 금액이 유효하지 않습니다",
        )
    }
}
