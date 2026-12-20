package com.exchange.core.api.trading.infrastructure.recovery.binding

import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemoteRecoveryFiles
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

internal fun splitBackupManifestSha256(settings: SplitTradingNodeSettings): String {
    val configuration = settings.configuration
    val manifest = BoundedTradingStateCodec().encodeManifest(configuration.topology.fundsManifest)
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { output ->
        output.writeUTF("exchange-split-backup-manifest-v1")
        output.writeUTF(settings.role.name)
        output.writeInt(settings.clusterId)
        output.writeUTF(configuration.resultTopologySha256)
        output.writeInt(manifest.size)
        output.write(manifest)
    }
    return RemoteRecoveryFiles.sha256(bytes.toByteArray())
}

internal fun splitBackupSourceSha256(
    executionSha256: String,
    sourceRunId: String,
): String = RemoteRecoveryFiles.sha256((executionSha256 + "\n" + sourceRunId).toByteArray(Charsets.UTF_8))
