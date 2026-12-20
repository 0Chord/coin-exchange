package com.exchange.core.api.trading.api.query

import com.exchange.core.api.common.TradingQueryHttp
import com.exchange.core.api.trading.api.TradingUserAuthentication
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.fill.OrderFillCursor
import com.exchange.core.api.trading.application.model.fill.OrderFillQueryResult
import com.exchange.core.api.trading.application.model.order.OrderListQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQueryFinancialStatus
import com.exchange.core.api.trading.application.model.order.OrderQueryRecord
import com.exchange.core.api.trading.application.model.order.OrderQueryResult
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.util.MultiValueMap
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

@RestController
@ConditionalOnProperty(name = ["exchange.market-data.delivery-only"], havingValue = "false", matchIfMissing = true)
@RequestMapping("/api/trading/v3")
internal class OrderQueryController(
    private val useCase: OrderQueryUseCase,
    environment: Environment,
) {
    private val authentication = TradingUserAuthentication(environment)

    @GetMapping("/markets/{marketId}/orders/{orderId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun get(
        http: HttpServletRequest,
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
        @PathVariable @NotBlank @Size(min = 34, max = 34) @Pattern(regexp = "O2[A-Za-z0-9_-]{32}") orderId: String,
        @RequestParam(defaultValue = "0") @PositiveOrZero minAdmissionSequence: Long,
    ): ResponseEntity<OrderQueryResponse> {
        val userId = if (authentication.required) authentication.owner(http) else null
        useCase.validateInput(marketId, orderId, minAdmissionSequence)
        val result =
            try {
                useCase.get(marketId, orderId, minAdmissionSequence)
            } catch (error: RuntimeException) {
                OrderQueryResult(TradingQueryHttp.failure(error))
            }
        if (userId != null && result.record != null && result.record?.userId != userId) return ResponseEntity.notFound().build()
        return ResponseEntity.status(TradingQueryHttp.status(result.code)).body(response(result))
    }

    @GetMapping("/orders", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getUserOrders(
        http: HttpServletRequest,
        @RequestParam parameters: MultiValueMap<String, String>,
    ): ResponseEntity<OrderListResponse> {
        val requestedUserId = requireNotNull(parameters["userId"]?.singleOrNull()) { "exactly one user ID is required" }
        authentication.requireOwner(http, requestedUserId)
        val limit = parameters["limit"]
        val pageSize = if (limit == null) 50 else requireNotNull(limit.singleOrNull()?.toIntOrNull()) { "invalid order page size" }
        val before =
            parameters["beforeAdmissionSequence"]?.let { cursor ->
                requireNotNull(cursor.singleOrNull()?.toLongOrNull()) { "invalid order page cursor" }
            }
        useCase.validateUserOrderListInput(userId = requestedUserId, limit = pageSize, beforeAdmissionSequence = before)
        val result =
            try {
                useCase.getUserOrders(userId = requestedUserId, limit = pageSize, beforeAdmissionSequence = before)
            } catch (error: RuntimeException) {
                OrderListQueryResult(TradingQueryHttp.failure(error))
            }
        val orders =
            result.orders?.map { order ->
                OrderListItemResponse(
                    orderId = order.orderId,
                    marketId = order.marketId,
                    side = order.side,
                    price = order.price,
                    state = order.state,
                    financialStatus = order.financialStatus,
                    initialQuantity = order.initialQuantity,
                    filledQuantity = order.filledQuantity,
                    remainingQuantity = order.remainingQuantity,
                    cancelledQuantity = order.cancelledQuantity,
                    notExecutedQuantity = order.notExecutedQuantity,
                    admissionSequence = order.admissionSequence,
                    orderType = order.orderType,
                    timeInForce = order.timeInForce,
                    quoteBudget = order.quoteBudget,
                    executedQuoteAmount = order.executedQuoteAmount,
                    actualFee = if (order.financialStatus == OrderQueryFinancialStatus.APPLIED) order.actualFee else null,
                    unusedQuoteBudget = order.unusedQuoteBudget,
                    releasedAmount = releasedMarketAmount(order),
                    terminationReason = order.terminationReason?.name,
                    referencePrice = order.referencePrice,
                    expiresAt = order.expiresAtEpochMillis?.let(Instant::ofEpochMilli),
                )
            }
        val response =
            OrderListResponse(
                code = result.code,
                orders = orders,
                nextBeforeAdmissionSequence = result.nextBeforeAdmissionSequence,
                coveredAdmissionSequence = result.progress?.coveredAdmissionSequence,
                freshness = result.progress?.freshness,
            )
        return ResponseEntity.status(TradingQueryHttp.status(result.code)).body(response)
    }

    @GetMapping("/markets/{marketId}/orders/{orderId}/fills", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getFills(
        http: HttpServletRequest,
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
        @PathVariable @NotBlank @Size(min = 34, max = 34) @Pattern(regexp = "O2[A-Za-z0-9_-]{32}") orderId: String,
        @RequestParam(defaultValue = "0") @PositiveOrZero minAdmissionSequence: Long,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) afterResultSequence: String?,
        @RequestParam(required = false) afterEngineSequence: String?,
    ): ResponseEntity<OrderFillQueryResponse> {
        val pageSize = if (limit == null) 50 else requireNotNull(limit.toIntOrNull()) { "invalid fill page size" }
        require(pageSize in 1..100) { "invalid fill page size" }
        val after =
            if (afterResultSequence == null && afterEngineSequence == null) {
                null
            } else {
                val resultSequence = requireNotNull(afterResultSequence?.toLongOrNull()) { "invalid result sequence in fill cursor" }
                val engineSequence = requireNotNull(afterEngineSequence?.toLongOrNull()) { "invalid engine sequence in fill cursor" }
                OrderFillCursor(resultSequence = resultSequence, engineSequence = engineSequence)
            }
        val userId = if (authentication.required) authentication.owner(http) else null
        useCase.validateInput(marketId, orderId, minAdmissionSequence)
        val result =
            try {
                if (userId != null) {
                    val owner = useCase.get(marketId, orderId, minAdmissionSequence)
                    if (owner.record == null) return ResponseEntity.status(TradingQueryHttp.status(owner.code)).build()
                    if (owner.record?.userId != userId) return ResponseEntity.notFound().build()
                }
                useCase.getFills(marketId, orderId, minAdmissionSequence, pageSize, after)
            } catch (error: RuntimeException) {
                OrderFillQueryResult(TradingQueryHttp.failure(error))
            }
        val found = result.code == OrderQueryCode.ORDER_FOUND
        val body =
            OrderFillQueryResponse(
                code = result.code.name,
                marketId = marketId.takeIf { found },
                orderId = orderId.takeIf { found },
                fills = result.fills.takeIf { found },
                nextCursor = result.nextCursor,
                coveredAdmissionSequence = result.progress?.coveredAdmissionSequence,
                settledFeeTotal = result.settledFeeTotal,
            )
        return ResponseEntity.status(TradingQueryHttp.status(result.code)).body(body)
    }

    private fun response(result: OrderQueryResult): OrderQueryResponse {
        val record = result.record
        val progress = result.progress
        return OrderQueryResponse(
            code = result.code.name,
            orderId = record?.orderId,
            marketId = record?.marketId,
            userId = record?.userId,
            side = record?.side?.name,
            orderType = record?.orderType?.name,
            timeInForce = record?.timeInForce?.name,
            price = record?.price,
            initialQuantity = record?.initialQuantity,
            admissionSequence = record?.admissionSequence,
            marketAdmissionSequence = record?.marketAdmissionSequence,
            filledQuantity = record?.filledQuantity,
            remainingQuantity = record?.remainingQuantity,
            cancelledQuantity = record?.cancelledQuantity,
            notExecutedQuantity = record?.notExecutedQuantity,
            state = record?.state?.name,
            financialStatus = record?.financialStatus?.name,
            pendingReason = record?.pendingReason?.name,
            resultStream =
                record?.resultStream?.let { stream ->
                    OrderQueryResultStreamResponse(
                        matchingLineageHigh = stream.matchingLineage.high,
                        matchingLineageLow = stream.matchingLineage.low,
                        fundsLineageHigh = stream.fundsLineage.high,
                        fundsLineageLow = stream.fundsLineage.low,
                        marketId = stream.marketId.value,
                        ownershipEpoch = stream.ownershipEpoch,
                        configurationVersion = stream.configurationVersion,
                        direction = stream.direction.name,
                    )
                },
            lastAffectedResultSequence = record?.lastAffectedResultSequence,
            financialThrough = record?.financialThrough,
            appliedRevision = progress?.appliedRevision,
            observedRevision = progress?.observedRevision,
            coveredAdmissionSequence = progress?.coveredAdmissionSequence,
            lifecycle = progress?.lifecycle?.name,
            freshness = result.freshness?.name,
            updatedAt = progress?.updatedAt,
            quoteBudget = record?.quoteBudget,
            executedQuoteAmount = record?.executedQuoteAmount,
            actualFee = if (record?.financialStatus == OrderQueryFinancialStatus.APPLIED) record.actualFee else null,
            unusedQuoteBudget = record?.unusedQuoteBudget,
            releasedAmount = record?.let(::releasedMarketAmount),
            terminationReason = record?.terminationReason?.name,
            referencePrice = record?.referencePrice,
            expiresAt = record?.expiresAtEpochMillis?.let(Instant::ofEpochMilli),
        )
    }

    /** 매칭의 미사용분과 금융 반영이 끝난 반환액을 구분한다. */
    private fun releasedMarketAmount(order: OrderQueryRecord): Long? {
        if (order.orderType != OrderType.MARKET || order.financialStatus != OrderQueryFinancialStatus.APPLIED) return null
        return if (order.side == Side.BUY) order.unusedQuoteBudget else Math.addExact(order.cancelledQuantity, order.notExecutedQuantity)
    }
}
