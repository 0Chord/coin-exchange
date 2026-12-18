package com.exchange.core.api.trading.infrastructure.history.snapshot

import java.io.DataInputStream
import java.io.InputStream

internal class SnapshotInput(
    stream: InputStream,
    private val role: String,
) : DataInputStream(stream) {
    fun presence(): Boolean {
        val tag = readUnsignedByte()
        require(tag in 0..1) { "invalid optional field presence" }
        return tag == 1
    }

    fun nullableLong(): Long? = if (presence()) readLong() else null

    inline fun <reified E : Enum<E>> enum(): E =
        enumValues<E>().getOrNull(readInt())
            ?: throw IllegalArgumentException("invalid matching snapshot enum")

    fun text(): String {
        val bytes = blob(1_024)
        return bytes.toString(Charsets.UTF_8).also { require(it.toByteArray(Charsets.UTF_8).contentEquals(bytes)) }
    }

    fun blob(maximum: Int): ByteArray {
        val length = readInt()
        require(length in 1..maximum) { "$role snapshot value length exceeds its bound" }
        return ByteArray(length).also(::readFully)
    }

    fun count(maximum: Int): Int =
        readInt().also {
            require(it in 0..minOf(maximum, 1_000_000)) { "$role snapshot row count exceeds its bound" }
        }

    fun <T> rows(
        max: Int,
        readRow: () -> T,
    ): List<T> = List(count(max)) { readRow() }
}
