package com.exchange.core.api.ledger.stream.application.model

import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import java.util.Collections

/** 같은 자금 출처와 로그 위치에서 나온 연속 분개. 별도 위치를 인자로 받지 않아 내용과 위치가 어긋나지 않는다. */
class LedgerPublicationFrame(
    batches: List<FundsLedgerBatch>,
) : LedgerPublicationEntry {
    val batches: List<FundsLedgerBatch> = Collections.unmodifiableList(batches.toList())
    override val position: LedgerPublicationPosition
    override val firstSequence: Long get() = batches.first().sequence
    override val batchCount: Int get() = batches.size
    override val canonicalBytes: Long get() = batches.sumOf { it.canonicalBytes }

    init {
        require(this.batches.isNotEmpty()) { "발행할 분개가 없습니다" }
        val first = this.batches.first()
        var previousSequence = first.sequence - 1
        for (batch in this.batches) {
            require(batch.lineage == first.lineage && batch.logPosition == first.logPosition && batch.sequence - 1 == previousSequence) {
                "한 번에 발행하는 분개는 자금 출처와 로그 위치가 같고 순번이 연속이어야 합니다"
            }
            previousSequence = batch.sequence
        }
        position = LedgerPublicationPosition(first.logPosition, this.batches.last().sequence)
    }
}
