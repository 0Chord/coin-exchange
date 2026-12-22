package com.exchange.core.api.market.application.model

data class MarketConfigurationActivationStatus(
    val configVersion: Long,
    val stage: MarketConfigurationStage,
    val reason: String? = null,
)
