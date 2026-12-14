package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.history.BoundedTradingStateCodec
import com.exchange.core.common.AssetId
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE

/** 등록한 release로부터 기존 시장 순서를 보존한 다음 실행 manifest를 만든다. */
internal fun marketActivationManifest(
    previous: TradingClusterManifest,
    registered: DevelopmentMarketRegistry,
    limits: TradingResourceLimits = previous.limits,
    legacyAssetScales: Map<AssetId, Int> = emptyMap(),
): TradingClusterManifest {
    val version = requireNotNull(registered.configurationVersion) { "DB에 등록한 거래 구성이 필요합니다" }
    require(version > previous.configurationVersion) { "등록한 버전이 현재 거래 구성보다 앞서야 합니다" }
    for (market in previous.markets) {
        val definition = registered[market.market.marketId]
        require(definition != null && definition.market == market.market && definition.feePolicySnapshot == market.feePolicySnapshot) {
            "기존 마켓의 거래 설정을 바꿀 수 없습니다"
        }
    }

    val existing = previous.markets.map { it.market.marketId }.toSet()
    val newMarkets = registered.all().filterNot { it.market.marketId in existing }
    require(newMarkets.isNotEmpty()) { "추가로 활성화할 마켓이 없습니다" }
    val firstOrdinal = Math.addExact(previous.markets.last().ordinal, 1)
    val nextMarkets =
        previous.markets +
            newMarkets.mapIndexed { index, context ->
                TradingMarketContext(context.market, context.feePolicySnapshot, Math.addExact(firstOrdinal, index))
            }
    val scopes = nextMarkets.map { it.market.marketId }.toSet()
    require(scopes.size <= limits.maxMarkets && registered.assetScales.size <= limits.maxAssets) { "마켓·자산 구성 한도를 초과합니다" }
    require(nextMarkets.all { it.market.quoteAssetId in registered.assetScales }) { "호가 자산의 소수 자릿수가 필요합니다" }
    val previousAssets = previous.markets.flatMap { listOf(it.market.baseAssetId, it.market.quoteAssetId) }.toSet()
    require(legacyAssetScales.keys.all { it in previousAssets }) { "현재 구성에 없는 자산의 기존 자릿수입니다" }
    require(legacyAssetScales.all { (asset, scale) -> (previous.assetScales[asset] ?: scale) == scale }) {
        "명시한 기존 자릿수가 현재 구성과 다릅니다"
    }
    val previousScales = legacyAssetScales + previous.assetScales
    require(previousAssets.all { it in previousScales }) { "기존 호가 자산의 자릿수를 명시해야 합니다" }
    require(previousScales.all { (asset, scale) -> registered.assetScales[asset] == scale }) { "기존 자산의 소수 자릿수가 다릅니다" }
    return TradingClusterManifest(
        lineage = previous.lineage,
        algorithmId = previous.algorithmId,
        executionArtifactSha256 = previous.executionArtifactSha256,
        schemaSha256 = previous.schemaSha256,
        configurationVersion = version,
        markets = nextMarkets,
        limits = limits,
        configurationMarkets = previous.configurationMarkets + (version to scopes),
        configuredAssetScales = registered.assetScales,
    )
}

/** 실행 경로나 Archive를 바꾸지 않고 운영자가 검토할 다음 manifest를 출력한다. */
fun main(args: Array<String>) {
    require(args.size in 2..4) { "기존 manifest와 새 manifest 절대 경로, 선택적으로 마켓·자산 한도를 지정하세요" }
    val previousFile = Path.of(args[0])
    val nextFile = Path.of(args[1])
    require(previousFile.isAbsolute && nextFile.isAbsolute && previousFile != nextFile)
    require(Files.size(previousFile) in 1..BoundedTradingStateCodec.MAX_MANIFEST_BYTES)
    val codec = BoundedTradingStateCodec()
    val previous = codec.decodeManifest(Files.readAllBytes(previousFile))
    val limits =
        previous.limits.copy(
            maxMarkets = args.getOrNull(2)?.toInt() ?: previous.limits.maxMarkets,
            maxAssets = args.getOrNull(3)?.toInt() ?: previous.limits.maxAssets,
        )
    require(limits.maxMarkets >= previous.limits.maxMarkets && limits.maxAssets >= previous.limits.maxAssets)
    val environment = System.getenv()
    val release = readDevelopmentMarkets(environment)
    val legacyScales = parseLegacyAssetScales(environment["EXCHANGE_MARKET_DATA_LEGACY_ASSET_SCALES"])
    val manifest = marketActivationManifest(previous, release, limits, legacyScales)
    val bytes = codec.encodeManifest(manifest)
    val temporary = Files.createTempFile(nextFile.parent, ".market-activation-", ".manifest")
    try {
        FileChannel.open(temporary, WRITE).use { file ->
            val content = ByteBuffer.wrap(bytes)
            while (content.hasRemaining()) file.write(content)
            file.force(true)
        }
        try {
            Files.createLink(nextFile, temporary)
        } catch (_: FileAlreadyExistsException) {
            require(Files.size(nextFile) == bytes.size.toLong() && Files.readAllBytes(nextFile).contentEquals(bytes)) {
                "다른 마켓 구성 파일을 덮어쓸 수 없습니다"
            }
        }
    } finally {
        Files.deleteIfExists(temporary)
    }
    println("CONFIRMED configVersion=${manifest.configurationVersion} sha256=${release.contentSha256} manifest=$nextFile")
}
