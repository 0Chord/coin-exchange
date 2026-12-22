package com.exchange.core.api.market.application.port

import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyReview
import com.exchange.core.api.market.application.model.PolicyStatus
import com.exchange.core.trading.policy.TradingPolicyRelease

interface PolicyStore {
    fun active(): TradingPolicyRelease

    fun edit(
        id: String,
        draft: PolicyDraft,
        author: String,
    ): PolicyReview

    fun validate(id: String): PolicyReview

    fun approve(
        version: Long?,
        approval: PolicyApproval,
        approver: String,
    ): PolicyApproval

    fun hasMembers(request: PolicyCommandKey): Boolean

    fun request(
        id: String,
        request: PolicyCommandKey,
        requester: String,
    ): PolicyStatus

    fun status(id: String): PolicyStatus

    fun abort(
        id: String,
        actor: String,
    ): PolicyStatus
}
