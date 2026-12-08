package com.exchange.core.api.trading.api

import com.exchange.core.api.trading.application.CandleInterval
import com.exchange.core.api.trading.application.CandleQueryResult
import com.exchange.core.api.trading.application.LatestSettledTradeQueryResult
import com.exchange.core.api.trading.application.OrderFillCursor
import com.exchange.core.api.trading.application.OrderFillQueryResult
import com.exchange.core.api.trading.application.OrderListQueryResult
import com.exchange.core.api.trading.application.OrderQueryCode
import com.exchange.core.api.trading.application.OrderQueryFinancialStatus
import com.exchange.core.api.trading.application.OrderQueryFreshness
import com.exchange.core.api.trading.application.OrderQueryOrderState
import com.exchange.core.api.trading.application.OrderQueryRecord
import com.exchange.core.api.trading.application.OrderQueryResult
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.PublicMarketDataUseCase
import com.exchange.core.api.trading.application.PublicOrderBookQueryResult
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.util.MultiValueMap
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

@RestController
@RequestMapping("/api/trading/v3")
internal class OrderQueryController(
    private val useCase: OrderQueryUseCase,
    private val marketData: PublicMarketDataUseCase,
) {
    @GetMapping("/markets/{marketId}/orders/{orderId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun get(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
        @PathVariable @NotBlank @Size(min = 34, max = 34) @Pattern(regexp = "O2[A-Za-z0-9_-]{32}") orderId: String,
        @RequestParam(defaultValue = "0") @PositiveOrZero minAdmissionSequence: Long,
    ): ResponseEntity<OrderQueryResponse> {
        useCase.validateInput(marketId, orderId, minAdmissionSequence)
        val result =
            try {
                useCase.get(marketId, orderId, minAdmissionSequence)
            } catch (error: RuntimeException) {
                OrderQueryResult(queryFailure(error))
            }
        return ResponseEntity.status(status(result.code)).body(response(result))
    }

    @GetMapping("/orders", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getUserOrders(
        @RequestParam parameters: MultiValueMap<String, String>,
    ): ResponseEntity<OrderListResponse> {
        val requestedUserId = requireNotNull(parameters["userId"]?.singleOrNull()) { "exactly one user ID is required" }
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
                OrderListQueryResult(queryFailure(error))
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
        return ResponseEntity.status(status(result.code)).body(response)
    }

    @GetMapping("/markets/{marketId}/orders/{orderId}/fills", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getFills(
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
        useCase.validateInput(marketId, orderId, minAdmissionSequence)
        val result =
            try {
                useCase.getFills(marketId, orderId, minAdmissionSequence, pageSize, after)
            } catch (error: RuntimeException) {
                OrderFillQueryResult(queryFailure(error))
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
        return ResponseEntity.status(status(result.code)).body(body)
    }

    @GetMapping("/markets/{marketId}/trades/latest", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getLatestSettledTrade(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
    ): ResponseEntity<LatestSettledTradeQueryResult> {
        useCase.validateMarket(marketId)
        val result =
            try {
                marketData.latestTrade(marketId)
            } catch (error: RuntimeException) {
                LatestSettledTradeQueryResult(queryFailure(error))
            }
        return ResponseEntity.status(status(result.code)).body(result)
    }

    @GetMapping("/markets/{marketId}/candles", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getCandles(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
        @RequestParam(required = false) interval: String?,
        @RequestParam(required = false) count: String?,
    ): ResponseEntity<CandleQueryResult> {
        useCase.validateMarket(marketId)
        val intervalCode = interval ?: "1m"
        val candleInterval =
            CandleInterval.entries.firstOrNull { it.code == intervalCode } ?: throw IllegalArgumentException("unsupported candle interval")
        val pageSize = if (count == null) 60 else requireNotNull(count.toIntOrNull()) { "invalid candle count" }
        require(pageSize in 1..200) { "invalid candle count" }
        val result =
            try {
                val window = marketData.candles(marketId, candleInterval, pageSize)
                if (window.result.code == OrderQueryCode.CANDLES_FOUND) {
                    window.result.copy(from = window.from, to = window.to)
                } else {
                    window.result
                }
            } catch (error: RuntimeException) {
                CandleQueryResult(queryFailure(error))
            }
        return ResponseEntity.status(status(result.code)).body(result)
    }

    @GetMapping("/markets/{marketId}/order-book", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getOrderBook(
        @PathVariable @NotBlank @Size(max = 256) marketId: String,
    ): ResponseEntity<PublicOrderBookQueryResult> {
        useCase.validateMarket(marketId)
        val result = marketData.orderBook(marketId)
        return ResponseEntity.status(status(result.code)).body(result)
    }

    private fun queryFailure(error: RuntimeException): OrderQueryCode =
        when (error) {
            is TransactionException, is DataAccessException -> OrderQueryCode.QUERY_UNAVAILABLE
            else -> throw error
        }

    private fun status(code: OrderQueryCode): Int =
        when (code) {
            OrderQueryCode.ORDER_FOUND, OrderQueryCode.LATEST_SETTLED_TRADE, OrderQueryCode.NO_SETTLED_TRADE_AS_OF -> 200
            OrderQueryCode.ORDER_LIST_FOUND, OrderQueryCode.CANDLES_FOUND, OrderQueryCode.ORDER_BOOK_FOUND -> 200
            OrderQueryCode.QUERY_CATCHING_UP -> 202
            OrderQueryCode.ORDER_NOT_FOUND_AS_OF -> 404
            OrderQueryCode.QUERY_NOT_READY, OrderQueryCode.QUERY_UNAVAILABLE, OrderQueryCode.QUERY_INCONSISTENT -> 503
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
                record?.resultStream?.let {
                    OrderQueryResultStreamResponse(
                        it.matchingLineage.high,
                        it.matchingLineage.low,
                        it.fundsLineage.high,
                        it.fundsLineage.low,
                        it.marketId.value,
                        it.ownershipEpoch,
                        it.configurationVersion,
                        it.direction.name,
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

internal data class OrderListResponse(
    val code: OrderQueryCode,
    val orders: List<OrderListItemResponse>?,
    val nextBeforeAdmissionSequence: Long?,
    val coveredAdmissionSequence: Long?,
    val freshness: OrderQueryFreshness?,
)

internal data class OrderListItemResponse(
    val orderId: String,
    val marketId: String,
    val side: Side,
    val price: Long?,
    val state: OrderQueryOrderState,
    val financialStatus: OrderQueryFinancialStatus,
    val initialQuantity: Long?,
    val filledQuantity: Long,
    val remainingQuantity: Long?,
    val cancelledQuantity: Long,
    val notExecutedQuantity: Long,
    val admissionSequence: Long,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val quoteBudget: Long?,
    val executedQuoteAmount: Long?,
    val actualFee: Long?,
    val unusedQuoteBudget: Long?,
    val releasedAmount: Long?,
    val terminationReason: String?,
    val referencePrice: Long?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val expiresAt: Instant? = null,
)
