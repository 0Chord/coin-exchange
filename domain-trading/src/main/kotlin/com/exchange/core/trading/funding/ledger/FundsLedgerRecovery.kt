package com.exchange.core.trading.funding.ledger

class FundsLedgerRecovery(
    val completeFromGenesis: Boolean,
    val retiredThrough: Long,
    val retiredLogPosition: Long,
    val retiredDigest: String,
    val digest: String,
    batches: List<FundsLedgerBatch>,
) {
    val batches: List<FundsLedgerBatch> = java.util.List.copyOf(batches)

    companion object {
        const val MAX_RETAINED_ENTRIES = 4_096
        const val MAX_RETAINED_BYTES = 4L * 1024 * 1024
        const val SNAPSHOT_BYTES = MAX_RETAINED_BYTES + 1_024
    }
}
