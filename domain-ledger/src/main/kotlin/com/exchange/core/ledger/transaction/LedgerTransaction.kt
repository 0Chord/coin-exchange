package com.exchange.core.ledger.transaction

import java.time.Instant

/**
 * 한 회계 사건의 분개를 자산별로 검증한다. 발생 시각과 원본 이벤트는 거래마다 보존하고,
 * 검증을 마친 분개 목록만 같은 값의 다른 거래와 공유한다.
 */
class LedgerTransaction(
    val ledgerTransactionId: String,
    val sourceEventId: String,
    val transactionType: LedgerTransactionType,
    val occurredAt: Instant,
    postings: List<LedgerPosting>,
) {
    val postings: List<LedgerPosting>

    init {
        val snapshot = java.util.List.copyOf(postings)
        requireBalancedPostings(snapshot)
        this.postings = postingLists.shareValidated(snapshot)
    }

    private companion object {
        val postingLists = LedgerPostingListPool()
    }
}
