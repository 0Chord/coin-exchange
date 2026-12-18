package com.exchange.core.api.market.application.model

import com.exchange.core.trading.policy.TradingPolicyChange

data class PolicyReview(
    val draftId: String,
    val revision: Long,
    val sha256: String,
    val author: String,
    val reason: String,
    val kind: String,
    val changedMarkets: List<String>,
    val memberCount: Int,
    val firstPrices: Map<String, String>,
    val bytes: Int,
    val maxBytes: Int,
    val draft: PolicyDraft,
) {
    internal fun change(
        lineage: String,
        id: String,
        seq: Long,
        previousHash: String,
    ): TradingPolicyChange =
        TradingPolicyChange(
            lineage,
            seq,
            id,
            previousHash,
            draft.expectedConfigurationVersion,
            draft.expectedPolicyVersion,
            draft.release,
            draft.members,
            draft.addedMarkets,
        )
}
