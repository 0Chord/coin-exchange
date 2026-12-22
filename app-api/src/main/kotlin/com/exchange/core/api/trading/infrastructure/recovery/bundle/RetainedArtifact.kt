package com.exchange.core.api.trading.infrastructure.recovery.bundle

import java.io.DataOutputStream

internal class RetainedArtifact(
    private val path: String,
    private val size: Long,
    private val sha256: String,
) {
    fun writeTo(out: DataOutputStream) {
        out.writeUTF(path)
        out.writeLong(size)
        out.writeUTF(sha256)
    }
}
