package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.PolicyAdminUseCase
import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyConflict
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyStatus
import com.exchange.core.api.market.application.model.PolicyUnavailable
import com.exchange.core.market.OrderValidationBudgetExceededException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

@RestController
@ConditionalOnProperty(name = ["exchange.market-data.delivery-only"], havingValue = "false", matchIfMissing = true)
@ConditionalOnProperty(name = ["exchange.policy-admin.enabled"], havingValue = "true")
@RequestMapping("/api/admin", produces = ["application/json"])
class PolicyAdminController(
    private val policies: PolicyAdminUseCase,
    private val auth: PolicyAuthentication,
) {
    @GetMapping("/policy-releases/active")
    fun active(request: HttpServletRequest): JsonNode = PolicyDocument.write(policies.active(auth.authenticate(request)))

    @PutMapping("/policy-drafts/{id}", consumes = ["application/json"])
    fun edit(
        @PathVariable id: String,
        request: HttpServletRequest,
    ): JsonNode {
        val operator = auth.authenticate(request)
        return PolicyDocument.write(policies.edit(id, PolicyDocument.read(request, PolicyDraft::class.java), operator))
    }

    @PostMapping("/policy-drafts/{id}/validate")
    fun validate(
        @PathVariable id: String,
        request: HttpServletRequest,
    ): JsonNode = PolicyDocument.write(policies.validate(id, auth.authenticate(request)))

    @PutMapping("/policy-releases/{version}", consumes = ["application/json"])
    fun approve(
        @PathVariable version: Long,
        request: HttpServletRequest,
    ): PolicyApproval {
        val operator = auth.authenticate(request)
        return policies.approve(version, PolicyDocument.read(request, PolicyApproval::class.java), operator)
    }

    @PutMapping("/policy-drafts/{id}/approval", consumes = ["application/json"])
    fun approveMembers(
        @PathVariable id: String,
        request: HttpServletRequest,
    ): PolicyApproval {
        val operator = auth.authenticate(request)
        val approval = PolicyDocument.read(request, PolicyApproval::class.java)
        require(approval.draftId == id)
        return policies.approve(null, approval, operator)
    }

    @PutMapping("/policy-changes/{id}", consumes = ["application/json"])
    fun request(
        @PathVariable id: String,
        request: HttpServletRequest,
    ): ResponseEntity<PolicyStatus> {
        val operator = auth.authenticate(request)
        val body = PolicyDocument.read(request, PolicyCommandKey::class.java)
        return ResponseEntity.accepted().body(policies.request(id, body, operator))
    }

    @GetMapping("/policy-changes/{id}")
    fun status(
        @PathVariable id: String,
        request: HttpServletRequest,
    ): PolicyStatus = policies.status(id, auth.authenticate(request))

    @PutMapping("/policy-changes/{id}/abort")
    fun abort(
        @PathVariable id: String,
        request: HttpServletRequest,
    ): PolicyStatus = policies.abort(id, auth.authenticate(request))

    @ExceptionHandler(PolicyUnavailable::class, IllegalStateException::class)
    fun unavailable() = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(mapOf("code" to "POLICY_STORE_UNAVAILABLE"))

    @ExceptionHandler(SecurityException::class)
    fun forbidden() = ResponseEntity.status(HttpStatus.FORBIDDEN).build<Void>()

    @ExceptionHandler(OrderValidationBudgetExceededException::class)
    fun validationBudgetExceeded() = ResponseEntity.badRequest().body(mapOf("code" to "ORDER_VALIDATION_BUDGET_EXCEEDED"))

    @ExceptionHandler(IllegalArgumentException::class, JacksonException::class, ArithmeticException::class)
    fun invalid() = ResponseEntity.badRequest().body(mapOf("code" to "INVALID_POLICY"))

    @ExceptionHandler(NoSuchElementException::class)
    fun missing() = ResponseEntity.notFound().build<Void>()

    @ExceptionHandler(PolicyConflict::class)
    fun conflict(error: PolicyConflict) = ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("code" to error.code))
}
