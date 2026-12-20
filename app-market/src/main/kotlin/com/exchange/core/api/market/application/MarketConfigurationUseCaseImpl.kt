package com.exchange.core.api.market.application

import com.exchange.core.api.market.application.model.MarketConfigurationActivationStatus
import com.exchange.core.api.market.application.model.MarketConfigurationError
import com.exchange.core.api.market.application.model.MarketConfigurationException
import com.exchange.core.api.market.application.model.MarketConfigurationRegistration
import com.exchange.core.api.market.application.model.MarketConfigurationRelease
import com.exchange.core.api.market.application.model.MarketConfigurationStage
import com.exchange.core.api.market.application.model.MarketConfigurationSummary
import com.exchange.core.api.market.application.port.MarketConfigurationActivation
import com.exchange.core.api.market.application.port.MarketConfigurationStore

class MarketConfigurationUseCaseImpl(
    private val marketConfigurationStore: MarketConfigurationStore,
    private val activation: MarketConfigurationActivation? = null,
) : MarketConfigurationUseCase {
    override fun register(
        version: Long,
        document: ByteArray,
    ): MarketConfigurationRegistration {
        requireVersion(version)
        if (document.isEmpty() || document.size > MarketConfigurationUseCase.MAX_DOCUMENT_BYTES) {
            throw MarketConfigurationException(MarketConfigurationError.INVALID_INPUT, "document", version)
        }
        return marketConfigurationStore.register(version, document)
    }

    override fun find(version: Long): MarketConfigurationRelease {
        requireVersion(version)
        return marketConfigurationStore.find(version)
            ?: throw MarketConfigurationException(MarketConfigurationError.NOT_FOUND, "lookup", version)
    }

    override fun activate(
        version: Long,
        sha256: String,
    ): MarketConfigurationActivationStatus {
        val release = find(version)
        if (sha256 != release.sha256) {
            throw MarketConfigurationException(MarketConfigurationError.CONTENT_CONFLICT, "activation-digest", version)
        }
        val selected =
            activation ?: throw MarketConfigurationException(MarketConfigurationError.RESULT_UNCONFIRMED, "activation-setup", version)
        return selected.activate(release)
    }

    override fun activationStatus(version: Long): MarketConfigurationActivationStatus {
        val release = find(version)
        return activation?.status(release) ?: MarketConfigurationActivationStatus(version, MarketConfigurationStage.REGISTERED)
    }

    override fun list(
        beforeVersion: Long?,
        limit: Int,
    ): List<MarketConfigurationSummary> {
        beforeVersion?.let(::requireVersion)
        if (limit !in 1..100) throw MarketConfigurationException(MarketConfigurationError.INVALID_INPUT, "limit")
        return marketConfigurationStore.list(beforeVersion, limit)
    }

    private fun requireVersion(version: Long) {
        if (version <= 0) throw MarketConfigurationException(MarketConfigurationError.INVALID_INPUT, "version")
    }
}
