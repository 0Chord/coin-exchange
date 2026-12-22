package com.exchange.core.api.market.application

import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyOperator
import com.exchange.core.api.market.application.model.PolicyStatus
import com.exchange.core.api.market.application.model.PolicyTemplate
import com.exchange.core.api.market.application.port.PolicyStore

class PolicyAdminUseCaseImpl(
    private val store: PolicyStore,
) : PolicyAdminUseCase {
    private fun id(key: String): String = key.also { require(it.matches(Regex("[a-zA-Z0-9._-]{1,64}"))) }

    override fun active(operator: PolicyOperator) = requireRole(operator, "READ").let { PolicyTemplate(store.active()) }

    override fun edit(
        key: String,
        draft: PolicyDraft,
        operator: PolicyOperator,
    ) = store.edit(id(key), draft, requireRole(operator, "EDIT"))

    override fun validate(
        key: String,
        operator: PolicyOperator,
    ) = requireRole(operator, "READ").let { store.validate(id(key)) }

    override fun approve(
        version: Long?,
        approval: PolicyApproval,
        operator: PolicyOperator,
    ): PolicyApproval {
        id(approval.draftId)
        return store.approve(version, approval, requireRole(operator, "APPROVE"))
    }

    override fun request(
        key: String,
        request: PolicyCommandKey,
        operator: PolicyOperator,
    ): PolicyStatus {
        val requester = requireRole(operator, "DEPLOY")
        id(request.draftId)
        if (store.hasMembers(request)) requireRole(operator, "MEMBERS")
        return store.request(id(key), request, requester)
    }

    override fun status(
        key: String,
        operator: PolicyOperator,
    ) = requireRole(operator, "READ").let { store.status(id(key)) }

    override fun abort(
        key: String,
        operator: PolicyOperator,
    ) = store.abort(id(key), requireRole(operator, "DEPLOY"))

    private fun requireRole(
        operator: PolicyOperator,
        role: String,
    ): String {
        if (role !in operator.roles) throw SecurityException()
        return operator.name
    }
}
