package com.exchange.core.trading.protocol.result

import com.exchange.core.common.Amount
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.matching.event.TradeExecuted

/** 자금이 체결 한 건에 실제로 반영한 분개와 양쪽 수수료다. */
data class SettledTrade(
    val trade: TradeExecuted,
    val transaction: LedgerTransaction,
    val makerFee: Amount,
    val takerFee: Amount,
) {
    init {
        validateSettlementTransaction(trade, transaction)
    }

    override fun equals(other: Any?): Boolean =
        other is SettledTrade && trade == other.trade && makerFee == other.makerFee && takerFee == other.takerFee &&
            transaction.ledgerTransactionId == other.transaction.ledgerTransactionId &&
            transaction.sourceEventId == other.transaction.sourceEventId &&
            transaction.occurredAt == other.transaction.occurredAt && transaction.postings == other.transaction.postings

    override fun hashCode(): Int =
        listOf(
            trade,
            makerFee,
            takerFee,
            transaction.ledgerTransactionId,
            transaction.sourceEventId,
            transaction.occurredAt,
            transaction.postings,
        ).hashCode()
}

internal fun validateSettlementTransaction(
    trade: TradeExecuted,
    transaction: LedgerTransaction,
) {
    require(transaction.transactionType == LedgerTransactionType.SETTLEMENT)
    require(transaction.sourceEventId == "MATCHING:${trade.marketId.value}:${trade.engineSequence}")
    require(transaction.postings.size <= 10)
}
