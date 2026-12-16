package com.exchange.core.api.trading.infrastructure.recovery.backup

import com.exchange.core.trading.request.topology.TradingClusterManifest
import java.nio.file.Files
import java.nio.file.Path

data class RemoteAeronBackupSettings(
    val runRoot: Path,
    val manifest: TradingClusterManifest,
    val consensusEndpoints: String,
    val advertisedHost: String = "127.0.0.1",
    val basePort: Int = 26_000,
    val clusterId: Int = 97,
    val authorityEpoch: Long = 1,
) {
    init {
        require(runRoot.isAbsolute && runRoot.normalize() == runRoot && !Files.isSymbolicLink(runRoot))
        require(consensusEndpoints.isNotBlank() && advertisedHost.isNotBlank() && advertisedHost != "0.0.0.0")
        require(basePort in 1024..65530 && authorityEpoch > 0 && clusterId >= 0)
    }
}
