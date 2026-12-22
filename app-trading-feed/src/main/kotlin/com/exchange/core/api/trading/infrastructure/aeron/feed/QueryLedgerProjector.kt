package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.ledger.stream.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery

internal class QueryLedgerProjector(
    private val store: OrderQueryFeedStore,
    private val namespace: OrderQueryNamespace,
    private val consumerId: String,
    private val client: OrderQuerySourceClient,
    private val acknowledgements: QueryFeedAcknowledgements,
) {
    private var retiredLedgerVerified = false

    fun resetVerification() {
        retiredLedgerVerified = false
    }

    fun project(
        bounds: FundsLedgerProgress?,
        failure: OrderQueryRecoveryFailure?,
    ): Int {
        if (bounds == null ||
            failure == OrderQueryRecoveryFailure.LEDGER_INCOMPLETE ||
            failure == OrderQueryRecoveryFailure.LEDGER_MISMATCH ||
            failure == OrderQueryRecoveryFailure.SOURCE_PROGRESS_MISMATCH
        ) {
            return 0
        }
        if (!retiredLedgerVerified) {
            store.verifyLedgerPrefix(bounds.retiredThrough)
            retiredLedgerVerified = true
        }
        return collectLedger(bounds)
    }

    private fun collectLedger(bounds: FundsLedgerProgress): Int {
        if (!bounds.completeFromGenesis) {
            throw OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, "초기 분개부터 보존됐는지 확인할 수 없다")
        }
        if (store.ledgerThrough() < bounds.retiredThrough) {
            throw OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, "원본에서 이미 정리한 분개가 DB에 없다")
        }
        if (bounds.retiredThrough == bounds.issued) return 0
        val batches = ArrayList<FundsLedgerBatch>(MAX_LEDGER_PAGE_ENTRIES)
        var readThrough = bounds.retiredThrough
        var remainingBytes = FundsLedgerRecovery.MAX_RETAINED_BYTES
        while (batches.size < MAX_LEDGER_PAGE_ENTRIES && readThrough < bounds.issued) {
            val next = Math.addExact(readThrough, 1L)
            val reply = client.request(OrderQuerySourceCommand.ReadLedger(consumerId, next))
            val batch = reply.ledgerBatch
            if (batch == null) {
                if (reply.code == "PRUNED" && store.ledgerThrough() >= next) {
                    return 0
                }
                if (reply.code == "NOT_READY") throw IllegalStateException("query ledger source is not ready")
                throw OrderQueryLedgerException(
                    OrderQueryRecoveryFailure.LEDGER_INCOMPLETE,
                    "원본에서 분개 묶음 ${next}을 확인할 수 없다 (${reply.code})",
                )
            }
            if (batch.lineage != namespace.fundsLineage || batch.sequence != next) {
                throw OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_MISMATCH, "분개 묶음의 출처나 순번이 다르다")
            }
            if (batch.canonicalBytes > remainingBytes) break
            batches.add(batch)
            remainingBytes -= batch.canonicalBytes
            readThrough = next
        }
        if (batches.isEmpty()) return 0

        val committedThrough = store.applyLedgerPage(batches)
        check(committedThrough == readThrough) { "원장 묶음의 커밋 순번이 다르다" }
        acknowledgements.acknowledgeLedger(committedThrough)
        return batches.size
    }
}
