package com.exchange.core.trading.runtime

import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.opening.OpeningBalanceRequestConflictException
import com.exchange.core.ledger.opening.OpeningBalanceResult
import com.exchange.core.order.OrderType
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.request.TradingOrderKey
import java.time.Instant

internal fun AdmissionBook.prepareDevelopmentBalance(
    opening: OpeningBalance,
    ledgerTransactionId: String,
    occurredAt: Instant,
): OpeningBalanceResult {
    checkUsable()
    val previous = previousPreparation(opening.preparationId)
    if (previous != null) {
        if (previous.result.opening != opening) {
            throw OpeningBalanceRequestConflictException("같은 준비 ID의 사용자·자산·금액이 다릅니다")
        }
        return previous.result.copy(alreadyPrepared = true)
    }

    prepareHistoryCapacity()
    val key = TradingBalanceKey(opening.userId, opening.assetId)
    val current = unusedOpeningBalance(key, opening)
    require(calculator.validIdentifier(ledgerTransactionId)) { "원장 거래 식별자가 잘못됐습니다" }
    val next = current.credit(opening.amount)
    val transaction = opening.transaction(ledgerTransactionId, occurredAt)
    checkUnusedTransaction(transaction)
    val result = OpeningBalanceResult(opening, ledgerTransactionId, occurredAt, alreadyPrepared = false)
    val record = BalancePreparationRecord(result, transaction)

    // 쓰기를 시작한 뒤에는 일부만 반영됐을 수 있다. 전부 끝나야 정상 사용을 허용한다.
    mutate {
        recordOpening(key, next, record)
        if (historyStore != null) {
            appendHistory(TradingHistoryBatch(nextHistoryOrdinal(), preparation = record, ledgerTransactions = listOf(transaction)))
        }
    }
    return result
}

internal fun AdmissionBook.admit(
    requestId: String,
    order: OrderAdmissionInput,
    market: MarketDefinition,
    feePolicySnapshot: TradingFeePolicySnapshot,
    ledgerTransactionId: String,
    occurredAt: Instant,
): AdmissionDecision {
    checkUsable()
    invalidIdentifiers(requestId, order)?.let { return it }

    val previous = previousRequest(order.userId, requestId)
    return admitResolved(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, previous)
}

internal fun AdmissionBook.admitWithContextCheck(
    requestId: String,
    order: OrderAdmissionInput,
    market: MarketDefinition,
    feePolicySnapshot: TradingFeePolicySnapshot,
    ledgerTransactionId: String,
    occurredAt: Instant,
    checkContext: (knownRequest: Boolean) -> Boolean,
): AdmissionDecision? {
    checkUsable()
    val previous = previousRequest(order.userId, requestId)
    if (!acceptsContext(previous != null, checkContext)) return null
    invalidIdentifiers(requestId, order)?.let { return it }
    return admitResolved(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, previous)
}

private fun AdmissionBook.invalidIdentifiers(
    requestId: String,
    order: OrderAdmissionInput,
): AdmissionDecision.Rejected? =
    when {
        !calculator.validIdentifier(requestId) -> AdmissionDecision.Rejected(OrderAdmissionResult.Reason.INVALID_REQUEST_IDENTIFIER)
        !calculator.validOrderIdentifiers(order) -> AdmissionDecision.Rejected(OrderAdmissionResult.Reason.INVALID_ORDER_IDENTIFIER)
        else -> null
    }

private fun AdmissionBook.admitResolved(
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

    prepareHistoryCapacity()
    val result = prepare(order, market, feePolicySnapshot, ledgerTransactionId, occurredAt)
    val request = AdmissionRequestRecord(requestId, order, market, feePolicySnapshot, ledgerTransactionId, occurredAt, result)
    when (result) {
        is AdmissionDecision.Accepted -> applyAccepted(result.record, request)
        is AdmissionDecision.Rejected -> rememberRejected(request)
    }
    return result
}

internal fun AdmissionBook.admit(
    order: OrderAdmissionInput,
    market: MarketDefinition,
    feePolicySnapshot: TradingFeePolicySnapshot,
    ledgerTransactionId: String,
    occurredAt: Instant,
): AdmissionDecision {
    checkUsable()
    prepareHistoryCapacity()
    val result = prepare(order, market, feePolicySnapshot, ledgerTransactionId, occurredAt)
    if (result is AdmissionDecision.Accepted) applyAccepted(result.record)
    return result
}

private fun AdmissionBook.prepare(
    order: OrderAdmissionInput,
    market: MarketDefinition,
    feePolicySnapshot: TradingFeePolicySnapshot,
    ledgerTransactionId: String,
    occurredAt: Instant,
): AdmissionDecision {
    val orderKey = TradingOrderKey(order.marketId, order.orderId)
    if (orderExists(orderKey)) {
        return AdmissionDecision.Rejected(OrderAdmissionResult.Reason.DUPLICATE_ORDER)
    }

    // 기존 통합 실행은 시장가 종료·반환 결과를 처리하지 않으므로 예약 전에 거절한다.
    if (order.orderType == OrderType.MARKET) return AdmissionDecision.Rejected(OrderAdmissionResult.Reason.UNSUPPORTED_ORDER_CONDITION)

    val assetId = market.reservationAsset(order.side)
    val currentBalance = currentBalance(order.userId, assetId)
    val calculation = calculator.calculate(order, market, feePolicySnapshot, currentBalance, ledgerTransactionId, occurredAt)
    if (calculation is OrderAdmissionResult.Rejected) return AdmissionDecision.Rejected(calculation.reason, calculation.insufficientBalance)

    val candidate = (calculation as OrderAdmissionResult.Calculated).candidate
    check(candidate.hasPreviousBalance(currentBalance)) { "후보가 읽은 잔고와 현재 잔고가 다릅니다" }
    check(candidate.order == order && candidate.market == market && candidate.feePolicySnapshot == feePolicySnapshot) {
        "후보의 주문·마켓·정책 연결이 다릅니다"
    }
    checkUnusedTransaction(candidate.reserveTransaction)
    return AdmissionDecision.Accepted(AdmissionRecord(Math.addExact(lastSequence, 1), candidate))
}

private fun AdmissionBook.applyAccepted(
    record: AdmissionRecord,
    request: AdmissionRequestRecord? = null,
) {
    val candidate = record.candidate
    mutate {
        recordAdmission(record, request)
        if (historyStore != null) {
            appendHistory(
                TradingHistoryBatch(
                    nextHistoryOrdinal(),
                    request = request,
                    admission = record,
                    reservations = listOf(candidate.reservation),
                    ledgerTransactions = listOf(candidate.reserveTransaction),
                ),
            )
        }
    }
}

private fun AdmissionBook.rememberRejected(request: AdmissionRequestRecord) {
    // 정상 거절도 요청 이력은 바뀐다. 기록이 끝나지 않으면 첫 답을 신뢰할 수 없다.
    mutate {
        recordRequest(request)
        if (historyStore != null) appendHistory(TradingHistoryBatch(nextHistoryOrdinal(), request = request))
    }
}
