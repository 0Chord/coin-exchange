package com.exchange.core.api.trading.application.model.order

import com.exchange.core.api.trading.application.model.requireOrderQueryText
import java.util.Collections

/** 생성 뒤 호출자가 목록을 바꿔 중복 판정의 의미를 바꿀 수 없다. */
class OrderQueryBatch(
    val batchId: String,
    val expectedRevision: Long,
    val coveredAdmissionSequence: Long,
    records: List<OrderQueryRecord>,
) {
    val records: List<OrderQueryRecord> = Collections.unmodifiableList(records.toList())

    init {
        requireOrderQueryText(batchId)
        require(expectedRevision >= 0 && coveredAdmissionSequence >= 0)
        require(this.records.all { it.admissionSequence <= coveredAdmissionSequence })
        require(
            this.records
                .map { it.orderId }
                .distinct()
                .size == this.records.size,
        ) { "duplicate order in batch" }
        require(
            this.records
                .map { it.marketId to it.marketAdmissionSequence }
                .distinct()
                .size == this.records.size,
        )
    }
}
