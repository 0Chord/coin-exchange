package com.exchange.core.trading.encoding

import java.nio.ByteBuffer
import java.security.MessageDigest

/** 식별자와 복구 원장은 길이 접두어가 붙은 UTF-8과 big-endian 정수를 같은 순서로 해시한다. */
internal class TradingDigest private constructor() {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val buffer = ByteBuffer.allocate(1024)
    private var writing = false

    fun writeByte(value: Int) {
        ensureSpace(1)
        buffer.put(value.toByte())
    }

    fun writeInt(value: Int) {
        ensureSpace(Int.SIZE_BYTES)
        buffer.putInt(value)
    }

    fun writeLong(value: Long) {
        ensureSpace(Long.SIZE_BYTES)
        buffer.putLong(value)
    }

    fun writeBytes(bytes: ByteArray) {
        ensureSpace(bytes.size)
        if (bytes.size > buffer.capacity()) digest.update(bytes) else buffer.put(bytes)
    }

    fun writeText(
        value: String,
        strict: Boolean = false,
    ) {
        if (value.length <= buffer.capacity() - Int.SIZE_BYTES && writeAscii(value)) return
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = strict)
        writeInt(bytes.size)
        writeBytes(bytes)
    }

    private fun writeAscii(value: String): Boolean {
        ensureSpace(Int.SIZE_BYTES + value.length)
        val start = buffer.position() + Int.SIZE_BYTES
        val bytes = buffer.array()
        for (i in value.indices) {
            val code = value[i].code
            if (code >= 0x80) return false
            bytes[start + i] = code.toByte()
        }
        buffer.putInt(value.length)
        buffer.position(start + value.length)
        return true
    }

    private fun ensureSpace(count: Int) {
        if (buffer.remaining() < count) flush()
    }

    private fun flush() {
        digest.update(buffer.array(), 0, buffer.position())
        buffer.clear()
    }

    companion object {
        private val writers = ThreadLocal.withInitial { TradingDigest() }

        internal inline fun sha256(crossinline write: (TradingDigest) -> Unit): ByteArray {
            val writer = writers.get()
            check(!writer.writing) { "nested trading digest" }
            writer.writing = true
            return try {
                write(writer)
                writer.flush()
                writer.digest.digest()
            } catch (failure: Throwable) {
                writers.remove()
                throw failure
            } finally {
                writer.writing = false
            }
        }
    }
}
