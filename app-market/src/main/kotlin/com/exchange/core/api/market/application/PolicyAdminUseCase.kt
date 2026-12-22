package com.exchange.core.api.market.application

import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyOperator
import com.exchange.core.api.market.application.model.PolicyReview
import com.exchange.core.api.market.application.model.PolicyStatus
import com.exchange.core.api.market.application.model.PolicyTemplate

interface PolicyAdminUseCase {
    fun active(operator: PolicyOperator): PolicyTemplate

    fun edit(
        key: String,
        draft: PolicyDraft,
        operator: PolicyOperator,
    ): PolicyReview

    fun validate(
        key: String,
        operator: PolicyOperator,
    ): PolicyReview

    fun approve(
        version: Long?,
        approval: PolicyApproval,
        operator: PolicyOperator,
    ): PolicyApproval

    fun request(
        key: String,
        request: PolicyCommandKey,
        operator: PolicyOperator,
    ): PolicyStatus

    fun status(
        key: String,
        operator: PolicyOperator,
    ): PolicyStatus

    fun abort(
        key: String,
        operator: PolicyOperator,
    ): PolicyStatus
}
