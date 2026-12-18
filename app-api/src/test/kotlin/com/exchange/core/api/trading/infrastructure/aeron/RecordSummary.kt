package com.exchange.core.api.trading.infrastructure.aeron

import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

internal fun collectRecordSummary(
    reports: Path,
    member: Int,
    copyRecords: (Path) -> Unit,
) {
    val target = Files.createTempDirectory(reports, "node$member-")
    try {
        copyRecords(target)
        Files.newBufferedWriter(reports.resolve("node$member-records.tsv")).use { summary ->
            summary.appendLine("path\tbytes\tsha256")
            Files.walk(target).use { paths ->
                paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.sorted().forEach { file ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val bytes = DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
                    summary.appendLine("${target.relativize(file)}\t$bytes\t${HexFormat.of().formatHex(digest.digest())}")
                }
            }
        }
    } finally {
        Files.walk(target).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
