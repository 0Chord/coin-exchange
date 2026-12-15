package com.exchange.core.trading.funding.ledger

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.protocol.result.postingTextBytes
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.tradingTextBytes

/** 한 자금 명령 또는 정산 결과의 분개다. 원장 순번과 원본 로그 위치를 함께 보존한다. */
class FundsLedgerBatch(
    val lineage: ClusterLineage,
    val sequence: Long,
    val logPosition: Long,
    transactions: List<LedgerTransaction>,
) {
    val transactions: List<LedgerTransaction> = java.util.List.copyOf(transactions)
    val canonicalBytes: Long

    init {
        require(sequence > 0 && logPosition > 0 && this.transactions.isNotEmpty())
        val kind = this.transactions.first().transactionType
        require(kind in SUPPORTED_TYPES)
        require(this.transactions.size == 1 || kind == LedgerTransactionType.SETTLEMENT)
        var bytes = 64L
        for ((index, transaction) in this.transactions.withIndex()) {
            val finalOrderRelease =
                kind == LedgerTransactionType.SETTLEMENT && index == this.transactions.lastIndex &&
                    transaction.transactionType == LedgerTransactionType.RELEASE &&
                    isImmediateOrderRelease(transaction)
            require((transaction.transactionType == kind || finalOrderRelease) && transaction.postings.size <= 10)
            bytes += 64L + tradingTextBytes(transaction.ledgerTransactionId) + tradingTextBytes(transaction.sourceEventId)
            bytes += 32L * transaction.postings.size + postingTextBytes(transaction)
        }
        require(bytes <= MAX_CANONICAL_BYTES) { "자금 명령의 분개 전송 한도를 초과했습니다" }
        canonicalBytes = bytes
    }

    private fun isImmediateOrderRelease(transaction: LedgerTransaction): Boolean {
        val id = transaction.ledgerTransactionId
        return (id.startsWith("F5") && transaction.sourceEventId == "MARKET_ORDER_TERMINATED:$id") ||
            (id.startsWith("F6") && transaction.sourceEventId == "LIMIT_IOC_TERMINATED:$id")
    }

    /** 주문 접수나 정산 메시지 한 건이 만든 분개는 같은 로그 위치에서 원장 순번으로 구분한다. */
    fun followsLogPosition(previous: Long): Boolean {
        if (logPosition != previous) return logPosition > previous
        return when (transactions.first().transactionType) {
            LedgerTransactionType.RESERVE, LedgerTransactionType.SETTLEMENT, LedgerTransactionType.RELEASE -> true
            LedgerTransactionType.OPENING, LedgerTransactionType.REVERSAL -> false
        }
    }

    /** 저장소에서도 재계산할 수 있도록 값의 순서와 인코딩을 고정한다. */
    fun digestAfter(previous: String): String = digestAfter(FundsLedgerDigest.fromHex(previous)).hex()

    internal fun digestAfter(previous: FundsLedgerDigest): FundsLedgerDigest = previous.append(lineage, sequence, logPosition, transactions)

    companion object {
        const val MAX_CANONICAL_BYTES = 2L * 1024 * 1024 - 64
        const val GENESIS_DIGEST = "0000000000000000000000000000000000000000000000000000000000000000"
        private val SUPPORTED_TYPES =
            setOf(
                LedgerTransactionType.OPENING,
                LedgerTransactionType.RESERVE,
                LedgerTransactionType.SETTLEMENT,
                LedgerTransactionType.RELEASE,
            )
    }
}
