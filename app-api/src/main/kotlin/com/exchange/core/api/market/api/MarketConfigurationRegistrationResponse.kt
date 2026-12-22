package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.model.MarketConfigurationRegistration

data class MarketConfigurationRegistrationResponse(
    val configVersion: Long,
    val sha256: String,
) {
    companion object {
        fun from(result: MarketConfigurationRegistration): MarketConfigurationRegistrationResponse =
            MarketConfigurationRegistrationResponse(result.configVersion, result.sha256)
    }
}
