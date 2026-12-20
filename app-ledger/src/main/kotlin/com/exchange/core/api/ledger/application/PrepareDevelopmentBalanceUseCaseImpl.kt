package com.exchange.core.api.ledger.application

import com.exchange.core.api.ledger.application.port.DevelopmentBalanceStore
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceResult

class PrepareDevelopmentBalanceUseCaseImpl(
    private val developmentBalanceStore: DevelopmentBalanceStore,
) : PrepareDevelopmentBalanceUseCase {
    override fun prepare(
        preparationId: String,
        userId: UserId,
        assetId: AssetId,
        amount: Amount,
    ): OpeningBalanceResult = developmentBalanceStore.prepare(OpeningBalance(preparationId, userId, assetId, amount))

    override fun ensureReceivingBalance(
        userId: UserId,
        assetId: AssetId,
    ) {
        OpeningBalance.validateAccount(userId, assetId)
        developmentBalanceStore.ensureReceivingBalance(userId, assetId)
    }
}
