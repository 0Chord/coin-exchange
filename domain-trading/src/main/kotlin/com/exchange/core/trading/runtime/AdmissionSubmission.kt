package com.exchange.core.trading.runtime

import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.OrderType
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.request.TradingOrderKey
import java.time.Instant

internal class AdmissionSubmission(
    private val book: AdmissionBook,
    private val calculator: OrderAdmissionCalculator,
    private val history: AdmissionHistory,
) {
    fun admit(
        requestId: String,
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): AdmissionDecision {
        book.checkUsable()
        invalidIdentifiers(requestId, order)?.let { return it }

        val previous = book.previousRequest(order.userId, requestId)
        return admitResolved(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, previous)
    }

    fun admitWithContextCheck(
        requestId: String,
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
        checkContext: (knownRequest: Boolean) -> Boolean,
    ): AdmissionDecision? {
        book.checkUsable()
        val previous = book.previousRequest(order.userId, requestId)
        if (!book.acceptsContext(previous != null, checkContext)) return null
        invalidIdentifiers(requestId, order)?.let { return it }
        return admitResolved(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, previous)
    }

    private fun invalidIdentifiers(
        requestId: String,
        order: OrderAdmissionInput,
    ): AdmissionDecision.Rejected? =
        when {
            !calculator.validIdentifier(requestId) -> AdmissionDecision.Rejected(OrderAdmissionResult.Reason.INVALID_REQUEST_IDENTIFIER)
            !calculator.validOrderIdentifiers(order) -> AdmissionDecision.Rejected(OrderAdmissionResult.Reason.INVALID_ORDER_IDENTIFIER)
            else -> null
        }

    private fun admitResolved(
        requestId: String,
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
        previous: AdmissionRequestRecord?,
    ): AdmissionDecision {
        if (previous != null) {
            return if (previous.order == order) {
                previous.result
            } else {
                AdmissionDecision.Rejected(OrderAdmissionResult.Reason.REQUEST_CONTENT_CONFLICT)
            }
        }

        history.prepareCapacity()
        val result = prepare(order, market, feePolicySnapshot, ledgerTransactionId, occurredAt)
        val request = AdmissionRequestRecord(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, result)
        when (result) {
            is AdmissionDecision.Accepted -> applyAccepted(result.record, request)
            is AdmissionDecision.Rejected -> rememberRejected(request)
        }
        return result
    }

    fun admit(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): AdmissionDecision {
        book.checkUsable()
        history.prepareCapacity()
        val result = prepare(order, market, feePolicySnapshot, ledgerTransactionId, occurredAt)
        if (result is AdmissionDecision.Accepted) applyAccepted(result.record)
        return result
    }

    private fun prepare(
        order: OrderAdmissionInput,
        market: MarketDefinition,
        feePolicySnapshot: TradingFeePolicySnapshot,
        ledgerTransactionId: String,
        occurredAt: Instant,
    ): AdmissionDecision {
        val orderKey = TradingOrderKey(order.marketId, order.orderId)
        if (book.orderExists(orderKey)) {
            return AdmissionDecision.Rejected(OrderAdmissionResult.Reason.DUPLICATE_ORDER)
        }

        if (order.orderType == OrderType.MARKET) return AdmissionDecision.Rejected(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION)

        val assetId = market.reservationAsset(order.side)
        val currentBalance = book.currentBalance(order.userId, assetId)
        val calculation = calculator.calculate(order, market, feePolicySnapshot, currentBalance, ledgerTransactionId, occurredAt)
        if (calculation is OrderAdmissionResult.Rejected) {
            return AdmissionDecision.Rejected(
                calculation.reason,
                calculation.insufficientBalance,
            )
        }

        val candidate = (calculation as OrderAdmissionResult.Calculated).candidate
        check(candidate.hasPreviousBalance(currentBalance)) { "후보가 읽은 잔고와 현재 잔고가 다릅니다" }
        check(candidate.order == order && candidate.market == market && candidate.feePolicySnapshot == feePolicySnapshot) {
            "후보의 주문·마켓·정책 연결이 다릅니다"
        }
        book.checkUnusedTransaction(candidate.reserveTransaction)
        return AdmissionDecision.Accepted(AdmissionRecord(Math.addExact(book.lastSequence, 1), candidate))
    }

    private fun applyAccepted(
        record: AdmissionRecord,
        request: AdmissionRequestRecord? = null,
    ) {
        book.mutate {
            book.recordAdmission(record, request)
            history.appendAdmission(record, request)
        }
    }

    private fun rememberRejected(request: AdmissionRequestRecord) {
        book.mutate {
            book.recordRequest(request)
            history.appendRejection(request)
        }
    }
}
