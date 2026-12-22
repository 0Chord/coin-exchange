package com.exchange.core.trading.runtime

import com.exchange.core.trading.history.AdmissionRecord

private const val SEGMENT_SIZE = 1_024

/** Long 순번의 구간별로 최초 승인 원본을 보관한다. 영속 이력이 있을 때만 빈 구간을 회수한다. */
internal class AdmissionSequenceIndex(
    releaseDurableSegments: Boolean,
) {
    private val segments: MutableMap<Long, MutableList<AdmissionRecord?>> = hashMapOf()
    private val sizes = if (releaseDurableSegments) hashMapOf<Long, Int>() else null

    operator fun get(sequence: Long): AdmissionRecord? {
        val index = sequence - 1
        return segments[index / SEGMENT_SIZE]?.get((index % SEGMENT_SIZE).toInt())
    }

    fun add(record: AdmissionRecord) {
        val index = record.sequence - 1
        val key = index / SEGMENT_SIZE
        val segment = segments.getOrPut(key) { MutableList(SEGMENT_SIZE) { null } }
        segment[(index % SEGMENT_SIZE).toInt()] = record
        if (sizes != null) sizes[key] = (sizes[key] ?: 0) + 1
    }

    fun remove(sequence: Long) {
        val counts = checkNotNull(sizes)
        val index = sequence - 1
        val key = index / SEGMENT_SIZE
        val segment = segments[key] ?: return
        segment[(index % SEGMENT_SIZE).toInt()] = null
        val remaining = checkNotNull(counts[key]) - 1
        if (remaining == 0) {
            segments.remove(key)
            counts.remove(key)
        } else {
            counts[key] = remaining
        }
    }
}
