package com.exchange.core.api.trading.application.port

import com.exchange.core.trading.FundsLedgerBatch
import java.util.Collections

/** 한 자금 출처에 대해 발행 권한을 얻은 동안 사용한다. */
internal interface FundsLedgerPublisher : AutoCloseable {
    /** 외부에 확정된 마지막 위치. 빈 이력으로 시작해도 안전할 때만 null을 반환한다. */
    fun resumePosition(): LedgerPublicationPosition?

    /** 분개 전체와 위치를 함께 확정한다. 권한을 잃거나 성공 여부가 불분명하면 예외를 던진다. */
    fun publish(frame: LedgerPublicationFrame)
}

internal data class LedgerPublicationPosition(
    val logPosition: Long,
    val ledgerSequence: Long,
) {
    init {
        require(logPosition > 0 && ledgerSequence > 0)
    }
}

/** 같은 자금 출처와 로그 위치에서 나온 연속 분개. 별도 위치를 인자로 받지 않아 내용과 위치가 어긋나지 않는다. */
internal class LedgerPublicationFrame(
    batches: List<FundsLedgerBatch>,
) {
    val batches: List<FundsLedgerBatch> = Collections.unmodifiableList(batches.toList())
    val position: LedgerPublicationPosition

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
