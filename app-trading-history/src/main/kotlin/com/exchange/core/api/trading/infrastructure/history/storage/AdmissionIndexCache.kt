package com.exchange.core.api.trading.infrastructure.history.storage

import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ENTRY_OVERHEAD_BYTES
import com.exchange.core.trading.history.AdmissionRecord
import java.lang.ref.WeakReference

/** 호출자는 이력 저장소의 모니터를 소유한다. 키의 바이트와 항목 수 모두 상한을 넘지 않는다. */
internal class AdmissionIndexCache(
    private val limits: TradingHistoryStorageLimits,
) {
    private val admissionIndexes = LinkedHashMap<HistoryKey, ByteArray>(16, 0.75f, true)

    private val admissionIdentities = LinkedHashMap<Long, WeakReference<AdmissionRecord>>(16, 0.75f, true)
    var admissionIndexBytes = 0L
        private set

    val size: Int get() = admissionIndexes.size
    val identityCount: Int get() = admissionIdentities.size

    fun contains(record: AdmissionRecord): Boolean = admissionIdentities[record.sequence]?.get() === record

    operator fun get(key: HistoryKey): ByteArray? = admissionIndexes[key]

    fun remember(record: AdmissionRecord) {
        if (limits.maximumCachedAdmissionIndexes == 0) return
        admissionIdentities[record.sequence] = WeakReference(record)
        while (admissionIdentities.size > limits.maximumCachedAdmissionIndexes) {
            val iterator = admissionIdentities.entries.iterator()
            iterator.next()
            iterator.remove()
        }
    }

    fun remember(
        key: HistoryKey,
        value: ByteArray,
    ) {
        if (key.bytes.first() != ADMISSION_INDEX) return
        val bytes = key.bytes.size.toLong() + value.size + ENTRY_OVERHEAD_BYTES
        val old = admissionIndexes.remove(key)
        if (old != null) admissionIndexBytes -= key.bytes.size.toLong() + old.size + ENTRY_OVERHEAD_BYTES
        if (limits.maximumCachedAdmissionIndexes == 0 || bytes > limits.maximumCachedAdmissionIndexBytes) return
        while (admissionIndexes.size >= limits.maximumCachedAdmissionIndexes ||
            bytes > limits.maximumCachedAdmissionIndexBytes - admissionIndexBytes
        ) {
            val iterator = admissionIndexes.entries.iterator()
            val first = iterator.next()
            val firstKeySize = first.key.bytes.size
            admissionIndexBytes -= firstKeySize.toLong() + first.value.size + ENTRY_OVERHEAD_BYTES
            iterator.remove()
        }
        admissionIndexes[key] = value
        admissionIndexBytes += bytes
    }

    fun clear() {
        admissionIndexes.clear()
        admissionIdentities.clear()
        admissionIndexBytes = 0
    }
}
