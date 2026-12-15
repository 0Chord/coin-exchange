package com.exchange.core.trading.history

import com.exchange.core.trading.admission.OrderAdmissionCandidate

/** 예약·원본·정책·원장을 후보에서 공유하고, 승인된 접수에만 순번을 붙인다. */
@ConsistentCopyVisibility
data class AdmissionRecord internal constructor(
    val sequence: Long,
    val candidate: OrderAdmissionCandidate,
)
