package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.market.infrastructure.configuration.parseLegacyAssetScales
import com.exchange.core.api.trading.infrastructure.aeron.market.initialMarketManifest
import com.exchange.core.api.trading.infrastructure.aeron.market.marketActivationManifest
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingResourceLimits
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE

/** 실행 중인 Archive를 건드리지 않고 검토할 거래 구성을 파일로 출력한다. */
fun main(args: Array<String>) {
    writeMarketManifest(args, System.getenv())
}

internal fun writeMarketManifest(
    args: Array<String>,
    environment: Map<String, String>,
) {
    val initial = args.firstOrNull() == "--initial"
    if (initial) {
        require(args.size == 5 || args.size == 7) { "--initial 출력경로 자금계보High 자금계보Low 알고리즘ID [마켓한도 자산한도]" }
    } else {
        require(args.size in 2..4) { "기존 manifest와 새 manifest 절대 경로, 선택적으로 마켓·자산 한도를 지정하세요" }
    }
    val nextFile = Path.of(args[1])
    require(nextFile.isAbsolute)
    val codec = BoundedTradingStateCodec()
    val release = MarketSettingsLoader.load(environment)
    val manifest =
        if (initial) {
            val defaults = TradingResourceLimits()
            val limits = if (args.size == 7) defaults.copy(maxMarkets = args[5].toInt(), maxAssets = args[6].toInt()) else defaults
            initialMarketManifest(release, ClusterLineage(args[2].toLong(), args[3].toLong()), args[4], limits)
        } else {
            nextManifest(args, environment, codec, release)
        }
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

private fun nextManifest(
    args: Array<String>,
    environment: Map<String, String>,
    codec: BoundedTradingStateCodec,
    release: MarketRegistry,
): TradingClusterManifest {
    val previousFile = Path.of(args[0])
    require(previousFile.isAbsolute && previousFile != Path.of(args[1]))
    require(Files.size(previousFile) in 1..BoundedTradingStateCodec.MAX_MANIFEST_BYTES)
    val previous = codec.decodeManifest(Files.readAllBytes(previousFile))
    val limits =
        previous.limits.copy(
            maxMarkets = args.getOrNull(2)?.toInt() ?: previous.limits.maxMarkets,
            maxAssets = args.getOrNull(3)?.toInt() ?: previous.limits.maxAssets,
        )
    require(limits.maxMarkets >= previous.limits.maxMarkets && limits.maxAssets >= previous.limits.maxAssets)
    val legacyScales = parseLegacyAssetScales(environment["EXCHANGE_MARKET_DATA_LEGACY_ASSET_SCALES"])
    return marketActivationManifest(previous, release, limits, legacyScales)
}
