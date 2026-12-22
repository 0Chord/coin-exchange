package com.exchange.core.trading.history

import com.exchange.core.trading.admission.OrderAdmissionResult

sealed class AdmissionDecision {
    data class Accepted(
        val record: AdmissionRecord,
    ) : AdmissionDecision()

    data class Rejected(
        val reason: OrderAdmissionResult.Reason,
        val insufficientBalance: OrderAdmissionResult.InsufficientBalance? = null,
    ) : AdmissionDecision()
}
