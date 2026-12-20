package com.exchange.core.api.market.application

import com.exchange.core.api.market.application.model.MemberTradingTerms

fun interface MemberTermsUseCase {
    fun terms(
        userId: String,
        marketId: String,
    ): MemberTradingTerms?
}
