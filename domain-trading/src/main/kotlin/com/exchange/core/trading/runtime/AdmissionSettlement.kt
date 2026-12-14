package com.exchange.core.trading.runtime

import com.exchange.core.trading.settlement.OrderSettlementCandidate

internal class AdmissionSettlement(
    private val book: AdmissionBook,
) {
    fun prepare(candidate: OrderSettlementCandidate): PreparedSettlement {
        validateSettlement(candidate)
        val preparation = PreparedSettlement(candidate)
        book.holdSettlement(preparation)
        return preparation
    }

    private fun validateSettlement(candidate: OrderSettlementCandidate) {
        book.checkUsable()
        candidate.balanceChanges.forEach {
            check(book.currentBalance(it.previous.userId, it.previous.assetId) == it.previous) { "정산 기준 잔고가 다릅니다" }
            check(it.next.userId == it.previous.userId && it.next.assetId == it.previous.assetId)
        }
        candidate.reservationChanges.forEach {
            check(book.currentReservation(it.previous.marketId, it.previous.orderId) == it.previous) { "정산 기준 예약이 다릅니다" }
            check(it.next.marketId == it.previous.marketId && it.next.orderId == it.previous.orderId)
        }
        if (candidate.settlements.size == 1) {
            book.checkUnusedTransaction(candidate.settlements[0].transaction)
        } else if (candidate.settlements.size > 1) {
            val batchTransactions = hashSetOf<String>()
            val batchEvents = hashSetOf<String>()
            candidate.settlements.forEach {
                book.checkUnusedTransaction(it.transaction)
                check(batchTransactions.add(it.transaction.ledgerTransactionId)) { "정산 묶음의 거래 ID가 중복됐습니다" }
                check(batchEvents.add(it.transaction.sourceEventId)) { "정산 묶음의 사건 ID가 중복됐습니다" }
            }
        }
    }
}
