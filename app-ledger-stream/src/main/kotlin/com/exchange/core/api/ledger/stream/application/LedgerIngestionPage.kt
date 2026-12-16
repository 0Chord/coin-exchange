package com.exchange.core.api.ledger.stream.application

import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionRecord
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource
import com.exchange.core.api.ledger.stream.application.port.FundsLedgerIngestionStore
import com.exchange.core.api.ledger.stream.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery

internal class LedgerIngestionPage(
    private val store: FundsLedgerIngestionStore,
    private val source: LedgerIngestionSource,
    initial: LedgerIngestionPosition?,
) {
    private val records = ArrayList<LedgerIngestionRecord>(MAX_LEDGER_PAGE_ENTRIES)
    private var bytes = 0L
    private var position = initial

    val firstOffset: Long? get() = records.firstOrNull()?.offset
    val nextOffset: Long? get() = position?.nextOffset

    fun needsCommitBefore(batch: FundsLedgerBatch): Boolean {
        val previous = records.lastOrNull()?.batch ?: return false
        return previous.sequence != batch.sequence - 1L ||
            records.size == MAX_LEDGER_PAGE_ENTRIES ||
            bytes + batch.canonicalBytes > FundsLedgerRecovery.MAX_RETAINED_BYTES
    }

    fun add(
        offset: Long,
        batch: FundsLedgerBatch,
    ) {
        records.add(LedgerIngestionRecord(offset, batch))
        bytes += batch.canonicalBytes
    }

    fun commit() {
        if (records.isEmpty()) return
        position = store.appendPage(position, source, records)
        records.clear()
        bytes = 0L
    }
}
