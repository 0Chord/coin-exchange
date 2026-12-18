package com.exchange.core.api.marketdata.application

import com.exchange.core.api.marketdata.application.model.PublicMarket
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarketRules
import com.exchange.core.api.marketdata.application.model.PublicOrderLimit
import com.exchange.core.api.marketdata.application.model.PublicPriceBand
import com.exchange.core.market.OrderRules
import com.exchange.core.trading.policy.PolicyAsset
import com.exchange.core.trading.policy.PolicyMarket
import com.exchange.core.trading.policy.TradingPolicyRelease
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.util.HexFormat

internal object AppliedMarketCatalog {
    private val canonical = JsonMapper.builder().build()

    fun from(
        configuration: PublicMarketCatalog,
        release: TradingPolicyRelease,
    ): PublicMarketCatalog {
        val version = release.version.toString()
        require(configuration.configurationVersion == release.configurationVersion.toString())
        val assets = release.assets.associateBy { it.assetId }
        val markets = release.markets.associateBy { it.marketId.value }
        require(markets.size == release.markets.size && markets.size == configuration.markets.size)
        val published =
            configuration.markets.map { market ->
                val terms = markets.getValue(market.marketId)
                val base = assets.getValue(terms.baseAssetId)
                val quote = assets.getValue(terms.quoteAssetId)
                project(market, terms, base, quote)
            }
        val hash = fingerprint(configuration.configurationVersion, version, published)
        return PublicMarketCatalog(configuration.configurationVersion, published, version, hash)
    }

    fun fingerprint(
        configurationVersion: String,
        version: String,
        markets: List<PublicMarket>,
    ): String {
        val bytes = canonical.writeValueAsBytes(listOf(configurationVersion, version, markets))
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private fun project(
        market: PublicMarket,
        terms: PolicyMarket,
        base: PolicyAsset,
        quote: PolicyAsset,
    ): PublicMarket {
        require(market.baseAssetId == base.assetId.value && market.baseAssetScale == base.scale)
        require(market.quoteAssetId == quote.assetId.value && market.quoteAssetScale == quote.scale)
        require(market.quantityStep == terms.executionStep.toString())
        val firstTick = OrderRules(terms.bands, null, null).firstTick(base.scale, terms.executionStep)
        val bands = terms.bands.dropWhile { it.tick < firstTick }.map { PublicPriceBand(it.fromInclusive.toString(), it.tick.toString()) }
        val limits =
            terms.limits.sortedBy { it.orderType.name + "/" + it.side.name }.map {
                PublicOrderLimit(
                    it.orderType.name,
                    it.side.name,
                    it.allowed.map { tif -> tif.name }.sorted(),
                    it.minimumAmount?.toString(),
                    it.maximumAmount?.toString(),
                )
            }
        return market.copy(
            priceTick = firstTick.toString(),
            marketOrderEnabled = terms.marketOrderProtectionBps != null,
            orderPolicy = null,
            rules =
                PublicMarketRules(
                    terms.marketRevision.toString(),
                    terms.status.name,
                    base.enabled && quote.enabled,
                    terms.entryStep.toString(),
                    bands,
                    limits,
                    terms.marketOrderProtectionBps,
                ),
        )
    }
}
