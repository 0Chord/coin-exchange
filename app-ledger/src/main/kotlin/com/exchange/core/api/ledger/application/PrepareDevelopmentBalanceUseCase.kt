package com.exchange.core.api.ledger.application

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalanceResult

/** 개발 환경의 초기 잔고와 수취 계좌를 준비한다. */
interface PrepareDevelopmentBalanceUseCase {
    fun prepare(
        preparationId: String,
        userId: UserId,
        assetId: AssetId,
        amount: Amount,
    ): OpeningBalanceResult

    fun ensureReceivingBalance(
        userId: UserId,
        assetId: AssetId,
    )
}
