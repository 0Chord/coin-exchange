package com.exchange.core.api.trading.api

import com.exchange.core.api.market.application.MemberTermsUseCase
import com.exchange.core.api.market.application.model.MemberTradingTerms
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@ConditionalOnProperty(name = ["exchange.market-data.delivery-only"], havingValue = "false", matchIfMissing = true)
@ConditionalOnExpression("\${exchange.policy-admin.enabled:false} or \${exchange.policy-publication.enabled:false}")
internal class MemberTermsController(
    private val useCase: MemberTermsUseCase,
    environment: Environment,
) {
    private val authentication = TradingUserAuthentication(environment)

    @GetMapping("/api/trading/v3/me/markets/{marketId}/terms")
    fun terms(
        request: HttpServletRequest,
        @PathVariable marketId: String,
    ): ResponseEntity<MemberTradingTerms> {
        val userId = authentication.owner(request)
        val terms =
            try {
                useCase.terms(userId, marketId)
            } catch (_: Exception) {
                throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
            } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(terms)
    }
}
