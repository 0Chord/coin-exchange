package com.exchange.core.trading.protocol.result

import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.request.tradingTextBytes

private val postingTextLengths =
    if (TradingSizeOptions.cachePostingLengths) ThreadLocal.withInitial(::PostingTextLengths) else null

/** 거래가 방어적으로 복사한 불변 항목에서 검증한 문자열 크기만 다시 쓴다. */
internal fun LedgerTransaction.postingTextBytes(): Long = postingTextLengths?.get()?.bytes(postings) ?: measurePostingTextBytes(postings)

private fun measurePostingTextBytes(postings: List<LedgerPosting>): Long {
    var length = 0L
    for (posting in postings) {
        length += tradingTextBytes(posting.accountId).toLong() + tradingTextBytes(posting.assetId.value)
    }
    return length
}

private class PostingTextLengths {
    private val keys = arrayOfNulls<List<LedgerPosting>>(256)
    private val lengths = LongArray(keys.size)

    fun bytes(postings: List<LedgerPosting>): Long {
        val index = System.identityHashCode(postings) and (keys.size - 1)
        if (keys[index] === postings) return lengths[index]
        val length = measurePostingTextBytes(postings)
        // 큰 항목은 계산하되 이 스레드가 그 목록을 계속 보관하지 않는다.
        if (length <= 1_024L) {
            lengths[index] = length
            keys[index] = postings
        }
        return length
    }
}
