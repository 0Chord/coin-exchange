package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceResultPayload

internal sealed interface FundingRequestOutcome {
    data class Confirmed(
        val result: DevelopmentBalanceResultPayload,
    ) : FundingRequestOutcome

    data class Unconfirmed(
        val reason: String,
        val transportAccepted: Boolean,
    ) : FundingRequestOutcome
}
