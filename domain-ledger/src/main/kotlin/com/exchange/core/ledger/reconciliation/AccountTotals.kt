package com.exchange.core.ledger.reconciliation

import com.exchange.core.common.Amount
import com.exchange.core.ledger.account.UserAccountType
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import java.math.BigInteger

/** 한 번의 대사 또는 복구 동안 한 사용자와 자산에 속한 금액만 합산한다. */
internal class AccountTotals(
    private val key: AccountKey,
) {
    private var ledgerAvailable = BigInteger.ZERO
    private var ledgerHold = BigInteger.ZERO
    private var reservationHold = BigInteger.ZERO
    var balance: Balance? = null

    fun post(
        type: UserAccountType,
        posting: LedgerPosting,
    ) {
        val amount = BigInteger.valueOf(posting.amount.value)
        val delta = if (posting.side == LedgerPostingSide.CREDIT) amount else -amount
        when (type) {
            UserAccountType.AVAILABLE -> ledgerAvailable += delta
            UserAccountType.HOLD -> ledgerHold += delta
        }
    }

    fun include(reservation: ReservationHold) {
        if (reservation.active()) reservationHold += BigInteger.valueOf(reservation.remainingAmount)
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
            ledgerAvailable = if (ledgerComplete) ledgerAvailable else null,
            ledgerHold = if (ledgerComplete) ledgerHold else null,
            reservationHold = reservationHold,
            available = balance?.let { BigInteger.valueOf(it.available.value) },
            hold = balance?.let { BigInteger.valueOf(it.hold.value) },
        )
}
