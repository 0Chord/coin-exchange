package com.exchange.core.trading.request.topology

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.market.MarketCatalog
import java.util.Collections

/** 고정한 실행 입력이다. 로컬 주소나 디렉터리는 포함하지 않는다. */
class TradingClusterManifest(
    val lineage: ClusterLineage,
    val algorithmId: String,
    val executionArtifactSha256: String,
    val schemaSha256: String,
    val configurationVersion: Long,
    markets: List<TradingMarketContext>,
    val limits: TradingResourceLimits,
    configurationMarkets: Map<Long, Set<MarketId>> = mapOf(configurationVersion to markets.map { it.market.marketId }.toSet()),
    configuredAssetScales: Map<AssetId, Int> = emptyMap(),
) {
    val markets: List<TradingMarketContext> = java.util.List.copyOf(markets)
    val configurationMarkets: Map<Long, Set<MarketId>> =
        Collections.unmodifiableMap(configurationMarkets.toSortedMap().mapValues { (_, ids) -> Collections.unmodifiableSet(ids.toSet()) })
    private val streamVersions: Map<MarketId, Long>
    val configuredAssetScales: Map<AssetId, Int> = Collections.unmodifiableMap(LinkedHashMap(configuredAssetScales))
    val assetScales: Map<AssetId, Int>

    init {
        require(algorithmId.isNotBlank() && algorithmId.length <= 128)
        require(executionArtifactSha256.matches(Regex("[0-9a-f]{64}")))
        require(schemaSha256.matches(Regex("[0-9a-f]{64}")))
        require(configurationVersion > 0 && markets.isNotEmpty())
        require(markets.map { it.market.marketId }.distinct().size == markets.size)
        require(markets.map { it.ordinal }.distinct().size == markets.size && markets.all { it.ordinal >= 0 })
        require(markets.map { it.ordinal } == markets.map { it.ordinal }.sorted())
        require(this.configurationMarkets.keys.all { it > 0 } && this.configurationMarkets.keys.lastOrNull() == configurationVersion)
        require(this.configurationMarkets.getValue(configurationVersion) == markets.map { it.market.marketId }.toSet())
        val firstVersions = linkedMapOf<MarketId, Long>()
        for ((version, ids) in this.configurationMarkets) {
            require(
                ids.size > firstVersions.size && ids.containsAll(firstVersions.keys),
            ) { "market configuration history must append markets" }
            for (id in ids) firstVersions.putIfAbsent(id, version)
        }
        streamVersions = firstVersions

        val scales = linkedMapOf<AssetId, Int>()

        fun addScale(
            asset: AssetId,
            scale: Int,
        ) {
            val recorded = scales.putIfAbsent(asset, scale)
            require(recorded == null || recorded == scale) { "conflicting scale for asset ${asset.value}" }
        }
        for (context in markets) addScale(context.market.baseAssetId, context.market.baseAssetScale)
        val marketAssets = markets.flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }.toSet()
        for ((asset, scale) in this.configuredAssetScales) {
            require(asset in marketAssets && scale in 0..18) { "invalid configured asset scale" }
            addScale(asset, scale)
        }
        for (context in markets) {
            val market = context.market
            market.rules.initial?.let { require(it.scale == this.configuredAssetScales[market.quoteAssetId]) }
        }
        assetScales = Collections.unmodifiableMap(scales)
    }

    fun requireAppendOnlySuccessor(next: TradingClusterManifest) {
        require(lineage == next.lineage && algorithmId == next.algorithmId)
        require(executionArtifactSha256 == next.executionArtifactSha256 && schemaSha256 == next.schemaSha256)
        require(next.configurationVersion > configurationVersion && next.markets.size > markets.size)
        require(next.markets.take(markets.size) == markets) { "기존 마켓 설정·순서를 변경할 수 없습니다" }
        require(
            next.configurationMarkets.entries
                .toList()
                .dropLast(1)
                .associate { it.toPair() } == configurationMarkets,
        ) {
            "선행 거래 구성 이력이 다릅니다"
        }
        require(MarketCatalog.hasUniquePairs(next.markets.map { it.market })) { "중복 거래쌍을 활성화할 수 없습니다" }
        require(assetScales.all { (asset, scale) -> next.assetScales[asset] == scale })
        require(next.markets.all { it.market.quoteAssetId in next.assetScales }) { "거래 자산의 소수 자릿수가 필요합니다" }
        require(limits.copy(maxMarkets = next.limits.maxMarkets, maxAssets = next.limits.maxAssets) == next.limits)
        require(next.limits.maxMarkets >= limits.maxMarkets && next.limits.maxAssets >= limits.maxAssets)
    }

    fun marketStreamVersion(marketId: MarketId): Long = streamVersions.getValue(marketId)

    internal fun supportsCommandVersion(
        marketId: MarketId,
        version: Long,
    ): Boolean = configurationMarkets[version]?.contains(marketId) == true

    override fun equals(other: Any?): Boolean =
        other is TradingClusterManifest && lineage == other.lineage && algorithmId == other.algorithmId &&
            executionArtifactSha256 == other.executionArtifactSha256 && schemaSha256 == other.schemaSha256 &&
            configurationVersion == other.configurationVersion && markets == other.markets && limits == other.limits &&
            configurationMarkets == other.configurationMarkets && configuredAssetScales == other.configuredAssetScales

    override fun hashCode(): Int {
        var hash = 31 + lineage.hashCode()
        hash = 31 * hash + algorithmId.hashCode()
        hash = 31 * hash + executionArtifactSha256.hashCode()
        hash = 31 * hash + schemaSha256.hashCode()
        hash = 31 * hash + configurationVersion.hashCode()
        hash = 31 * hash + markets.hashCode()
        hash = 31 * hash + limits.hashCode()
        hash = 31 * hash + configurationMarkets.hashCode()
        return 31 * hash + configuredAssetScales.hashCode()
    }
}
