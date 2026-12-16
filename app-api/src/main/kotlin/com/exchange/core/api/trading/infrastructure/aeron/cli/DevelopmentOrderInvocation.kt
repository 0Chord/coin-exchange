package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandPayload

internal data class DevelopmentOrderInvocation(
    val config: DevelopmentFundingSettings,
    val command: AdmissionCommandPayload,
    val structured: Boolean,
)
