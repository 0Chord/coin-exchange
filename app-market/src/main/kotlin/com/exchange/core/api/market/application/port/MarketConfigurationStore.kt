package com.exchange.core.api.market.application.port

import com.exchange.core.api.market.application.model.MarketConfigurationRegistration
import com.exchange.core.api.market.application.model.MarketConfigurationRelease
import com.exchange.core.api.market.application.model.MarketConfigurationSummary

interface MarketConfigurationStore {
    fun register(
        version: Long,
        document: ByteArray,
    ): MarketConfigurationRegistration

    fun find(version: Long): MarketConfigurationRelease?

    fun list(
        beforeVersion: Long?,
        limit: Int,
    ): List<MarketConfigurationSummary>
}
