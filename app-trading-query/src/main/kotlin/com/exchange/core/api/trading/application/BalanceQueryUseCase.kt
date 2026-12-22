package com.exchange.core.api.trading.application

import com.exchange.core.api.trading.application.model.balance.BalanceQueryResult

interface BalanceQueryUseCase {
    fun get(
        userId: String,
        assetId: String,
    ): BalanceQueryResult
}
