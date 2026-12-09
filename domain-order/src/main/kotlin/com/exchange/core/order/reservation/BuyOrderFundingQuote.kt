package com.exchange.core.order.reservation

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.fee.FeeRate

/** 매수 대금과 수수료 예약액을 quote 자산의 최소 단위로 표현한 견적. */
data class BuyOrderFundingQuote(
    val quoteAssetId: AssetId,
    val tradeBudgetAmount: Amount,
    val feeReserveAmount: Amount,
    val totalRequiredAmount: Amount,
    val feeReserveRate: FeeRate,
) {
    init {
        require(tradeBudgetAmount.value > 0) {
            "BUY trade budget must be positive"
        }

        require(tradeBudgetAmount <= totalRequiredAmount) {
            "BUY trade budget must not exceed total required amount"
        }

        require(feeReserveAmount <= totalRequiredAmount) {
            "fee reserve must not exceed total required amount"
        }

        require(
            feeReserveAmount.value ==
                totalRequiredAmount.value - tradeBudgetAmount.value,
        ) {
            "BUY trade budget and fee reserve must equal total required amount"
        }
    }
}
