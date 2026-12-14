package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.Amount
import com.exchange.core.ledger.account.UserAccountType
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.ExactAssetBalance
import java.math.BigInteger

/** 한 번의 대사 또는 복구 동안 한 사용자와 자산에 속한 금액만 합산한다. */
internal class AccountTotals(
    private val key: AccountKey,
) {
    private val ledgerAvailable = ExactAssetBalance(key.assetId)
    private val ledgerHold = ExactAssetBalance(key.assetId)
    private val reservationHold = ExactAssetBalance(key.assetId)
    var balance: Balance? = null

    fun ledgerBalance(type: UserAccountType): ExactAssetBalance =
        when (type) {
            UserAccountType.AVAILABLE -> ledgerAvailable
            UserAccountType.HOLD -> ledgerHold
        }

    fun include(reservation: ReservationHold) {
        if (reservation.active()) reservationHold.add(reservation.remainingAmount)
    }

    fun restoredBalance(): Balance =
        Balance(
            key.userId,
            key.assetId,
            Amount(ledgerAvailable.longValueExact()),
            Amount(ledgerHold.longValueExact()),
        )

    fun snapshot(ledgerComplete: Boolean): ReconciliationAccount =
        ReconciliationAccount(
            userId = key.userId,
            assetId = key.assetId,
            ledgerAvailable = if (ledgerComplete) ledgerAvailable.toBigInteger() else null,
            ledgerHold = if (ledgerComplete) ledgerHold.toBigInteger() else null,
            reservationHold = reservationHold.toBigInteger(),
            available = balance?.let { BigInteger.valueOf(it.available.value) },
            hold = balance?.let { BigInteger.valueOf(it.hold.value) },
        )
}
