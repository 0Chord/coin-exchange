package com.exchange.core.api.trading.infrastructure.persistence.ledger

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import java.time.Instant

internal data class StoredLedgerTransaction(
    val id: String,
    val sourceEventId: String,
    val type: LedgerTransactionType,
    val occurredAt: String,
    val postings: List<StoredLedgerPosting>,
) {
    fun toTransaction(): LedgerTransaction =
        LedgerTransaction(
            id,
            sourceEventId,
            type,
            Instant.parse(occurredAt),
            postings.map { LedgerPosting(it.accountId, AssetId(it.assetId), it.side, Amount(it.amount)) },
        )

    companion object {
        fun from(transaction: LedgerTransaction): StoredLedgerTransaction =
            StoredLedgerTransaction(
                transaction.ledgerTransactionId,
                transaction.sourceEventId,
                transaction.transactionType,
                transaction.occurredAt.toString(),
                transaction.postings.map { StoredLedgerPosting(it.accountId, it.assetId.value, it.side, it.amount.value) },
            )
    }
}
