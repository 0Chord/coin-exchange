package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.model.MarketConfigurationException

data class MarketConfigurationFailureResponse(
    val code: String,
    val stage: String,
    val configVersion: Long?,
) {
    companion object {
        fun from(error: MarketConfigurationException): MarketConfigurationFailureResponse =
            MarketConfigurationFailureResponse(error.code.name, error.stage, error.configVersion)
    }
}
