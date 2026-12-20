package com.exchange.core.api.market.application.port

import com.exchange.core.api.market.application.model.MarketConfigurationActivationStatus
import com.exchange.core.api.market.application.model.MarketConfigurationRelease

interface MarketConfigurationActivation {
    fun activate(release: MarketConfigurationRelease): MarketConfigurationActivationStatus

    fun status(release: MarketConfigurationRelease): MarketConfigurationActivationStatus
}
