package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.MAX_CONTROL_BYTES
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.RECOVERY_VERSION
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.SCHEMA
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

internal object QuerySourceFrame {
    fun frame(
        kind: Int,
        version: Int = 1,
        maxBytes: Int = MAX_CONTROL_BYTES,
        block: QuerySourceOutput.() -> Unit,
    ): ByteArray {
        require(version in 1..RECOVERY_VERSION)
        val bytes = ByteArrayOutputStream()
        QuerySourceOutput(bytes).use { output ->
            output.writeShort(SCHEMA)
            output.writeByte(version)
            output.writeByte(kind)
            output.block()
        }
        val encodedBytes = bytes.toByteArray()
        require(encodedBytes.size <= maxBytes)
        return encodedBytes
    }

    fun <T> read(
        bytes: ByteArray,
        kind: Int,
        version: Int = 1,
        maxBytes: Int = MAX_CONTROL_BYTES,
        block: QuerySourceInput.() -> T,
    ): T {
        require(version in 1..RECOVERY_VERSION)
        require(bytes.size in 13..maxBytes)
        return try {
            QuerySourceInput(ByteArrayInputStream(bytes)).use { input ->
                require(input.readUnsignedShort() == SCHEMA && input.readUnsignedByte() == version && input.readUnsignedByte() == kind)
                val decoded = input.block()
                require(input.read() == -1)
                decoded
            }
        } catch (failure: IOException) {
            throw IllegalArgumentException("invalid query frame", failure)
        }
    }
}
