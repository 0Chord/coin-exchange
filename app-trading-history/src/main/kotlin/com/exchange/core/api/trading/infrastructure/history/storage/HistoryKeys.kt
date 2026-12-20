package com.exchange.core.api.trading.infrastructure.history.storage

import java.nio.ByteBuffer

/** 이력의 데이터와 보조 인덱스가 공유하는 키 형식이다. 숫자와 문자열은 기존 바이트 순서를 유지한다. */
internal object HistoryKeys {
    const val REQUEST_DATA: Byte = 1
    const val ADMISSION_DATA: Byte = 2
    const val COMPLETION_DATA: Byte = 3
    const val PREPARATION_DATA: Byte = 4
    const val RESERVATION_DATA: Byte = 5
    const val TRANSACTION_DATA: Byte = 6
    const val REQUEST_INDEX: Byte = 11
    const val ADMISSION_INDEX: Byte = 12
    const val COMPLETION_INDEX: Byte = 13
    const val PREPARATION_INDEX: Byte = 14
    const val TRANSACTION_INDEX: Byte = 16
    const val SOURCE_INDEX: Byte = 17
    const val METADATA: Byte = 20
    const val SNAPSHOT_WRITTEN_BYTES: Byte = 21
    const val ENTRY_OVERHEAD_BYTES = 128L

    fun key(
        prefix: Byte,
        vararg values: String,
    ): ByteArray {
        var size = 1
        for (value in values) {
            size = Math.addExact(size, Math.addExact(Int.SIZE_BYTES, Math.multiplyExact(value.length, Char.SIZE_BYTES)))
        }
        val buffer = ByteBuffer.allocate(size).put(prefix)
        for (value in values) {
            buffer.putInt(value.length)
            for (character in value) buffer.putChar(character)
        }
        return buffer.array()
    }

    fun numberKey(
        prefix: Byte,
        vararg values: Long,
    ): ByteArray =
        ByteBuffer
            .allocate(1 + values.size * Long.SIZE_BYTES)
            .put(prefix)
            .apply {
                values.forEach {
                    require(it >= 0)
                    putLong(it)
                }
            }.array()
}
