package com.exchange.core.trading.runtime

import com.exchange.core.trading.settlement.OrderSettlementCandidate

private fun AdmissionBook.validateSettlement(candidate: OrderSettlementCandidate) {
    checkUsable()
    candidate.balanceChanges.forEach {
        check(currentBalance(it.previous.userId, it.previous.assetId) == it.previous) { "정산 기준 잔고가 다릅니다" }
        check(it.next.userId == it.previous.userId && it.next.assetId == it.previous.assetId)
    }
    candidate.reservationChanges.forEach {
        check(currentReservation(it.previous.marketId, it.previous.orderId) == it.previous) { "정산 기준 예약이 다릅니다" }
        check(it.next.marketId == it.previous.marketId && it.next.orderId == it.previous.orderId)
    }
    if (candidate.settlements.size == 1) {
        checkUnusedTransaction(candidate.settlements[0].transaction)
    } else if (candidate.settlements.size > 1) {
        val batchTransactions = hashSetOf<String>()
        val batchEvents = hashSetOf<String>()
        candidate.settlements.forEach {
            checkUnusedTransaction(it.transaction)
            check(batchTransactions.add(it.transaction.ledgerTransactionId)) { "정산 묶음의 거래 ID가 중복됐습니다" }
            check(batchEvents.add(it.transaction.sourceEventId)) { "정산 묶음의 사건 ID가 중복됐습니다" }
        }
    }
}

/** 자금 검증 뒤 정상 입구를 잠가 반영 시점까지 기준 잔고·예약·원장 이력을 보존한다. */
internal fun AdmissionBook.prepareSettlement(candidate: OrderSettlementCandidate): PreparedSettlement {
    validateSettlement(candidate)
    val preparation = PreparedSettlement(candidate)
    holdSettlement(preparation)
    return preparation
}
