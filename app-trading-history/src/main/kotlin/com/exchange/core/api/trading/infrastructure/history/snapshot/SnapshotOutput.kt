package com.exchange.core.api.trading.infrastructure.history.snapshot

import java.io.DataOutputStream
import java.io.OutputStream

internal class SnapshotOutput(
    stream: OutputStream,
) : DataOutputStream(stream) {
    fun nullableLong(value: Long?) {
        writeBoolean(value != null)
        if (value != null) writeLong(value)
    }

    fun text(value: String) = blob(value.toByteArray(Charsets.UTF_8), 1_024)

    fun blob(
        bytes: ByteArray,
        maximum: Int = 64 * 1_024,
    ) {
        require(bytes.size in 1..maximum)
        writeInt(bytes.size)
        write(bytes)
    }

    fun <T> rows(
        rows: Collection<T>,
        writeRow: (T) -> Unit,
    ) {
        require(rows.size <= 1_000_000)
        writeInt(rows.size)
        rows.forEach(writeRow)
    }
}
