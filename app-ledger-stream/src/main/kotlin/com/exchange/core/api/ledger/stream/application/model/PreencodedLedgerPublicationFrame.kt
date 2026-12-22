package com.exchange.core.api.ledger.stream.application.model

import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.topology.ClusterLineage

/** Disposable benchmark payload already encoded as a single or grouped Kafka record. */
class PreencodedLedgerPublicationFrame(
    val lineage: ClusterLineage,
    override val position: LedgerPublicationPosition,
    override val firstSequence: Long,
    override val canonicalBytes: Long,
    val grouped: Boolean,
    val payload: ByteArray,
) : LedgerPublicationEntry {
    override val batchCount: Int = Math.toIntExact(position.ledgerSequence - firstSequence + 1)

    init {
        require(firstSequence > 0 && batchCount in 1..4_096 && grouped == (batchCount > 1))
        require(payload.isNotEmpty() && payload.size.toLong() <= FundsLedgerBatch.MAX_CANONICAL_BYTES)
        val batchPayloadBytes = payload.size.toLong() - if (grouped) Int.SIZE_BYTES else 0
        require(canonicalBytes in batchPayloadBytes..FundsLedgerBatch.MAX_CANONICAL_BYTES)
    }
}
