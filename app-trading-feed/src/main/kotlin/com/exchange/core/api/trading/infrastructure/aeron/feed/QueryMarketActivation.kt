package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.feed.OrderQueryMarketActivation
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration

object QueryMarketActivation {
    fun from(configuration: SplitTradingConfiguration): OrderQueryMarketActivation? {
        val previous = configuration.previousConfiguration ?: return null
        val genesis = configuration.genesisConfiguration.topology.fundsManifest
        val requiredPreviousAssetScales =
            genesis.markets
                .map { it.market.quoteAssetId }
                .filterNot(genesis.assetScales::containsKey)
                .map { it.value }
                .toSet()
        return OrderQueryMarketActivation(
            previousSourceIdentities = generateSequence(previous) { it.previousConfiguration }.map { it.topologySha256 }.toSet(),
            requiredPreviousAssetScales = requiredPreviousAssetScales,
            assetScales =
                configuration.topology.fundsManifest.assetScales
                    .mapKeys { it.key.value },
        )
    }
}
