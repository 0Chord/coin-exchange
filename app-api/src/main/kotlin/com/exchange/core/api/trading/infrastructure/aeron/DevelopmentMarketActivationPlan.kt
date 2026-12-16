package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.market.infrastructure.configuration.parseLegacyAssetScales
import com.exchange.core.api.trading.infrastructure.aeron.market.marketActivationManifest
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE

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
    val release = MarketSettingsLoader.load(environment)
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
