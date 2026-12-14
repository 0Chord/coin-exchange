package com.exchange.core.ledger.transaction

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId

/** 한 계정에 기록할 차변 또는 대변 한 줄. 금액이 0인 항목은 기록하지 않는다. */
data class LedgerPosting(
    val accountId: String,
    val assetId: AssetId,
    val side: LedgerPostingSide,
    val amount: Amount,
) {
    init {
        require(accountId.isNotBlank()) { "ledger posting accountId must not be blank" }
        require(amount.value > 0) { "ledger posting amount must be positive" }
    }

    /** 자산별 차변 합계에서 대변 합계를 뺄 때의 부호다. */
    internal fun signedAmount(): Long =
        when (side) {
            LedgerPostingSide.DEBIT -> amount.value
            LedgerPostingSide.CREDIT -> -amount.value
        }
}
