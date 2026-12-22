package com.exchange.core.api.market.application

import com.exchange.core.api.market.application.model.AppliedPolicy
import com.exchange.core.api.market.application.model.MemberTradingTerms

class MemberTermsUseCaseImpl(
    private val read: (String) -> AppliedPolicy,
) : MemberTermsUseCase {
    override fun terms(
        userId: String,
        marketId: String,
    ): MemberTradingTerms? {
        val proof = read(userId)
        val release = proof.release
        check(release.version > 0 && proof.logPosition > 0) { "policy not activated" }
        val market = release.markets.singleOrNull { it.marketId.value == marketId } ?: return null
        val tierId = proof.tierId ?: release.defaultTierId
        val fees = market.rates.getValue(tierId)
        return MemberTradingTerms(
            userId,
            marketId,
            release.configurationVersion.toString(),
            release.version.toString(),
            market.marketRevision.toString(),
            proof.memberRevision.toString(),
            tierId,
            market.scheduleVersion.toString(),
            fees.makerFeeRate.partsPerMillion.toString(),
            fees.takerFeeRate.partsPerMillion.toString(),
            proof.logPosition.toString(),
        )
    }
}
