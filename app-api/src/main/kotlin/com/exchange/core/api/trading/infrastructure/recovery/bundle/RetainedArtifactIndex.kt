package com.exchange.core.api.trading.infrastructure.recovery.bundle

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

internal class RetainedArtifactIndex(
    private val classpath: List<String>,
    private val files: List<RetainedArtifact>,
) {
    fun encode(
        executionSha256: String,
        manifestSha256: String,
    ): ByteArray {
        val stream = ByteArrayOutputStream()
        DataOutputStream(stream).use { out ->
            out.writeInt(MAGIC)
            out.writeUTF(executionSha256)
            out.writeUTF(manifestSha256)
            out.writeInt(classpath.size)
            classpath.forEach(out::writeUTF)
            out.writeInt(files.size)
            files.forEach { artifact -> artifact.writeTo(out) }
        }
        return stream.toByteArray()
    }

    companion object {
        const val MAGIC = 0x52414232
    }
}
