package com.exchange.core.api.trading.infrastructure.aeron

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal class TradingVerificationSources(
    project: Path,
) {
    private val root = project.toAbsolutePath().normalize()

    fun fingerprints(scenarioFiles: List<String>): Map<String, String> {
        val files = sortedSetOf<String>()
        for (source in productSources) {
            val directory = root.resolve(source).normalize()
            check(Files.isDirectory(directory)) { "검증 대상 소스 폴더가 없습니다: $source" }
            val before = files.size
            Files.walk(directory).use { paths ->
                paths
                    .filter { it.toString().endsWith(".kt") || it.toString().endsWith(".proto") }
                    .forEach { file -> files.add(root.relativize(file).toString().replace(File.separatorChar, '/')) }
            }
            check(files.size > before) { "검증 대상 소스가 비어 있습니다: $source" }
        }
        files.add("src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/TradingVerificationSources.kt")
        files.addAll(scenarioFiles)
        val digest = MessageDigest.getInstance("SHA-256")
        val hex = HexFormat.of()
        return files.associateWith { path ->
            val file = root.resolve(path)
            check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "검증 파일을 찾을 수 없습니다: $path" }
            hex.formatHex(digest.digest(Files.readAllBytes(file)))
        }
    }

    private companion object {
        val productSources =
            listOf(
                "src/main/kotlin/com/exchange/core/api/trading/infrastructure",
                "../app-trading-engine/src/main/kotlin",
                "../app-trading-recovery/src/main/kotlin",
                "../app-trading-history/src/main/kotlin",
                "../app-trading-protocol/src/main/kotlin",
                "../app-trading-protocol/src/main/proto",
            )
    }
}
