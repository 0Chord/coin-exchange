package com.exchange.core.api.trading.infrastructure.aeron.service

import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.admission.ExecuteAdmissionPayload

internal sealed interface FundingInput {
    data class Funding(
        val value: DevelopmentBalanceCommandPayload,
    ) : FundingInput

    data class Admission(
        val value: AdmissionCommandPayload,
    ) : FundingInput

    data class Execution(
        val value: ExecuteAdmissionPayload,
    ) : FundingInput
}
