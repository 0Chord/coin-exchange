package com.exchange.core.api.config

import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.marketdata.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.TradingPolicyRelease

internal class MarketPublicationReadiness(
    private val feed: ArchiveOrderQueryFeedWorker,
    private val source: PublicMarketCatalogSource,
    private val cache: RedisMarketDataCache,
) {
    fun ready(release: TradingPolicyRelease): Boolean {
        val verified = feed.verifiedConfiguration ?: return false
        val topology = verified.topology
        val manifest = topology.fundsManifest
        if (release.configurationVersion != manifest.configurationVersion ||
            release.configurationHash != PolicyTopology.configurationHash(manifest, topology.assignments)
        ) {
            return false
        }
        val catalog = source.read() ?: return false
        if (catalog.configurationVersion != release.configurationVersion.toString()) return false
        return cache.hasVerifiedPolicy(release, catalog) && feed.verifiedConfiguration === verified
    }
}
