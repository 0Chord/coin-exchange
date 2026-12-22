package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.model.MarketConfigurationRelease
import java.time.Instant

data class MarketConfigurationReleaseResponse(
    val configVersion: Long,
    val sha256: String,
    val document: String,
    val createdAt: Instant,
) {
    companion object {
        fun from(result: MarketConfigurationRelease): MarketConfigurationReleaseResponse =
            MarketConfigurationReleaseResponse(result.configVersion, result.sha256, result.document, result.createdAt)
    }
}
