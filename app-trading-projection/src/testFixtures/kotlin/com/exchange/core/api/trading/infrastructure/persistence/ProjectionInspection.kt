package com.exchange.core.api.trading.infrastructure.persistence

import com.exchange.core.trading.funding.ledger.FundsLedgerBatch

object ProjectionInspection {
    fun verifySourceReads(store: PostgresOrderQueryStore) = store.database.verifySourceReads()

    fun ledgerPage(
        query: PostgresOrderQueryStore,
        feed: PostgresOrderQueryFeedStore,
    ): List<FundsLedgerBatch> =
        query.database.withTransaction {
            query.database.lockedProgress()
            feed.ledger.readLedgerPage(0)
        }
}
