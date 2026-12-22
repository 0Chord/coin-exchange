package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionResultPayload

internal sealed interface OrderRequestOutcome {
    data class Confirmed(
        val result: AdmissionResultPayload,
    ) : OrderRequestOutcome

    data class Unconfirmed(
        val reason: String,
        val transportAccepted: Boolean,
    ) : OrderRequestOutcome
}
