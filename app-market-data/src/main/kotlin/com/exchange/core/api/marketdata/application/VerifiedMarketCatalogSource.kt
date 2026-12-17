package com.exchange.core.api.marketdata.application

import com.exchange.core.api.marketdata.application.model.PublicMarket
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicOrderPolicy
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.trading.application.port.MarketCatalogPublicationGuard
import com.exchange.core.common.AssetId
import com.exchange.core.trading.request.topology.TradingClusterManifest

class VerifiedMarketCatalogSource(
    private val sourceIdentity: String,
    manifest: TradingClusterManifest,
    genesis: TradingClusterManifest?,
    legacyScales: Map<AssetId, Int>,
    private val verifiedVersion: () -> Long?,
    private val publication: MarketCatalogPublicationGuard,
) : PublicMarketCatalogSource {
    private val version = manifest.configurationVersion
    private val assetScales: Map<AssetId, Int>
    private val catalog: PublicMarketCatalog?

    init {
        val assets = manifest.markets.flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }.toSet()
        require(legacyScales.keys.all { it in assets }) { "활성 배치에 없는 자산의 기존 자릿수입니다" }
        require(legacyScales.all { (asset, scale) -> manifest.assetScales[asset]?.let { it == scale } ?: true }) {
            "기존 자릿수와 적용할 마켓 구성의 자릿수가 다릅니다"
        }
        if (genesis != null) {
            val missing = genesis.markets.map { it.market.quoteAssetId }.filterNot(genesis.assetScales::containsKey)
            require(missing.all(legacyScales::containsKey)) { "마켓 추가 전에 기존 호가 자산의 자릿수를 지정해야 합니다" }
        }
        assetScales = legacyScales + manifest.assetScales
        catalog = buildCatalog(manifest)
    }

    override val enabled: Boolean get() = catalog != null

    override fun read(): PublicMarketCatalog? = catalog?.takeIf { verifiedVersion() == version }

    override fun publishIfCurrent(
        catalog: PublicMarketCatalog,
        publish: () -> Unit,
    ) {
        if (read() != catalog) return
        val marketIds = catalog.markets.map { it.marketId }.toSet()
        publication.publishCatalogIfCurrent(sourceIdentity, marketIds, assetScales.mapKeys { it.key.value }, publish)
    }

    private fun buildCatalog(manifest: TradingClusterManifest): PublicMarketCatalog? {
        val markets =
            manifest.markets.mapNotNull { context ->
                val definition = context.market
                val quoteScale = assetScales[definition.quoteAssetId] ?: return@mapNotNull null
                PublicMarket(
                    marketId = definition.marketId.value,
                    baseAssetId = definition.baseAssetId.value,
                    quoteAssetId = definition.quoteAssetId.value,
                    baseAssetScale = definition.baseAssetScale,
                    quoteAssetScale = quoteScale,
                    priceTick = definition.priceTick.toString(),
                    quantityStep = definition.quantityStep.toString(),
                    marketOrderEnabled = definition.supportsMarketOrders(),
                    orderPolicy = PublicOrderPolicy.from(definition),
                )
            }
        if (markets.size != manifest.markets.size) return null
        return PublicMarketCatalog(version.toString(), markets.sortedBy { it.marketId })
    }
}
