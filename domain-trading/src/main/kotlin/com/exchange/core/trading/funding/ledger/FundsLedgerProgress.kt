package com.exchange.core.trading.funding.ledger

data class FundsLedgerProgress(
    val issued: Long,
    val retiredThrough: Long,
    val completeFromGenesis: Boolean,
    val digest: String,
) {
    init {
        require(retiredThrough in 0..issued && FundsLedgerBatch.validDigest(digest))
        require(issued > 0L || digest == FundsLedgerBatch.GENESIS_DIGEST)
    }
}
