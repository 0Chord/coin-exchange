package com.exchange.core.api.trading.infrastructure.history.storage

/** 고정 8 MiB 부재 조회 필터다. 포화되어도 정확한 조회만 늘어나며 이력이 누락되지는 않는다. */
internal class TradingHistoryKeyFilter(
    wordCount: Int = 1 shl 20,
) {
    init {
        require(wordCount > 0 && wordCount <= (1 shl 20) && wordCount and (wordCount - 1) == 0)
    }

    private val words = LongArray(wordCount)
    private val mask = wordCount * Long.SIZE_BITS - 1

    fun add(key: ByteArray) {
        var hash = hash(key)
        val step = (hash ushr 32).toInt() or 1
        repeat(4) {
            val bit = hash.toInt() and mask
            words[bit ushr 6] = words[bit ushr 6] or (1L shl (bit and 63))
            hash += step
        }
    }

    fun mightContain(key: ByteArray): Boolean {
        var hash = hash(key)
        val step = (hash ushr 32).toInt() or 1
        repeat(4) {
            val bit = hash.toInt() and mask
            if (words[bit ushr 6] and (1L shl (bit and 63)) == 0L) return false
            hash += step
        }
        return true
    }

    private fun hash(key: ByteArray): Long {
        var hash = -3750763034362895579L
        for (value in key) hash = (hash xor (value.toLong() and 255)) * 1099511628211L
        hash = (hash xor (hash ushr 33)) * -49064778989728563L
        hash = (hash xor (hash ushr 33)) * -4265267296055464877L
        return hash xor (hash ushr 33)
    }
}
