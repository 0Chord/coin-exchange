package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import java.math.BigInteger

/** 손상 기록이 있으면 원장 합계를, 잔고 행이 없으면 DB 잔고를 null로 남긴다. */
data class ReconciliationAccount(
    val userId: UserId,
    val assetId: AssetId,
    val ledgerAvailable: BigInteger?,
    val ledgerHold: BigInteger?,
    val reservationHold: BigInteger,
    val available: BigInteger?,
    val hold: BigInteger?,
) {
    internal fun collectDifferences(differences: MutableList<ReconciliationDifference>) {
        if (available == null || hold == null) {
            differences +=
                ReconciliationDifference(
                    ReconciliationItem.MISSING_BALANCE,
                    userId,
                    assetId,
                    reason = "원장 또는 예약 근거의 DB 잔고 행이 없습니다",
                )
            return
        }
        difference(ReconciliationItem.AVAILABLE, ledgerAvailable, available)?.let(differences::add)
        difference(ReconciliationItem.HOLD, ledgerHold, hold)?.let(differences::add)
        difference(ReconciliationItem.RESERVATION_HOLD, reservationHold, hold)?.let(differences::add)
    }

    private fun difference(
        item: ReconciliationItem,
        expected: BigInteger?,
        actual: BigInteger,
    ): ReconciliationDifference? {
        if (expected == null || expected == actual) return null
        return ReconciliationDifference(item, userId, assetId, expected, actual)
    }
}
