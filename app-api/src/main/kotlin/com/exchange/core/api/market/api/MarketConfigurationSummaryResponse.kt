package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.model.MarketConfigurationSummary
import java.time.Instant

data class MarketConfigurationSummaryResponse(
    val configVersion: Long,
    val sha256: String,
    val createdAt: Instant,
) {
    companion object {
        fun from(result: MarketConfigurationSummary): MarketConfigurationSummaryResponse =
            MarketConfigurationSummaryResponse(result.configVersion, result.sha256, result.createdAt)
    }
}
