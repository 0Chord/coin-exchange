package com.exchange.core.api.trading.api.query

import com.exchange.core.api.trading.api.TradingUserAuthentication
import com.exchange.core.api.trading.application.BalanceQueryUseCase
import com.exchange.core.api.trading.application.model.balance.BalanceQueryCode
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@ConditionalOnProperty(name = ["exchange.market-data.delivery-only"], havingValue = "false", matchIfMissing = true)
@RequestMapping("/api/trading/v3")
internal class BalanceQueryController(
    private val useCase: BalanceQueryUseCase,
    environment: Environment,
) {
    private val authentication = TradingUserAuthentication(environment)

    @GetMapping("/users/{userId}/balances/{assetId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getBalance(
        http: HttpServletRequest,
        @PathVariable userId: String,
        @PathVariable assetId: String,
    ): ResponseEntity<BalanceQueryResponse> {
        authentication.requireOwner(http, userId)
        val result = useCase.get(userId, assetId)
        val response =
            when (result.code) {
                BalanceQueryCode.BALANCE_FOUND -> {
                    BalanceQueryResponse(
                        code = result.code,
                        userId = userId,
                        assetId = assetId,
                        available = result.available,
                        reserved = result.reserved,
                        asOfLedgerSequence = result.projectedThrough,
                    )
                }

                BalanceQueryCode.BALANCE_NOT_FOUND -> {
                    BalanceQueryResponse(code = result.code, asOfLedgerSequence = result.projectedThrough)
                }

                BalanceQueryCode.QUERY_CATCHING_UP -> {
                    BalanceQueryResponse(
                        code = result.code,
                        projectedThroughLedgerSequence = result.projectedThrough,
                        observedLedgerSequence = result.observedThrough,
                    )
                }

                else -> {
                    BalanceQueryResponse(code = result.code)
                }
            }
        return ResponseEntity.status(result.code.status).body(response)
    }
}
