package com.exchange.core.api.trading.infrastructure.history.storage

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.COMPLETION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.COMPLETION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ENTRY_OVERHEAD_BYTES
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.METADATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.PREPARATION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.PREPARATION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.REQUEST_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.REQUEST_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.RESERVATION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.SOURCE_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.TRANSACTION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.TRANSACTION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.key
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.numberKey
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryStore.PreparedTradingHistoryBatch
import java.nio.ByteBuffer

internal class HistoryTransitionEncoder(
    private val limits: TradingHistoryStorageLimits,
    private val codec: TradingHistoryCodec,
    private val read: (ByteArray) -> ByteArray?,
    private val canReferenceAdmission: (AdmissionRecord) -> Boolean,
) {
    /** 한 승인 순번이 서로 다른 원본을 가리키면 저장 전에 거절한다. 참조로 대체할 수 없는 완료 기록은 원문을 보존한다. */
    fun encode(
        batch: TradingHistoryBatch,
        ownerProof: PreparedTradingHistoryBatch?,
        maximumAdmissionSequence: Long,
    ): HistoryWrite {
        val puts = ArrayList<HistoryPut>()
        var encodedBytes = 0L

        fun put(
            key: ByteArray,
            value: ByteArray,
        ) {
            encodedBytes = Math.addExact(encodedBytes, key.size.toLong() + value.size + ENTRY_OVERHEAD_BYTES)
            check(encodedBytes <= limits.maximumPendingBytes) { "one trading history transition exceeds the pending byte limit" }
            puts.add(HistoryPut(HistoryKey(key), value))
        }
        batch.request?.let {
            val target = numberKey(REQUEST_DATA, batch.ordinal)
            val accepted = it.result as? AdmissionDecision.Accepted
            val value =
                if (accepted != null && accepted.record === batch.admission) {
                    codec.encodeReferencedRequest(it)
                } else {
                    codec.encodeRequest(it)
                }
            put(target, value)
            put(key(REQUEST_INDEX, it.order.userId.value, it.requestId), target)
        }
        batch.admission?.let {
            val target = numberKey(ADMISSION_DATA, it.sequence)
            val value = codec.encodeAdmission(it)
            val previous =
                if (ownerProof != null && it.sequence > maximumAdmissionSequence) {
                    null
                } else {
                    read(target)
                }
            check(previous == null || previous.contentEquals(value)) { "history admission sequence changed its original value" }
            put(target, value)
            put(key(ADMISSION_INDEX, it.candidate.order.marketId.value, it.candidate.order.orderId.value), target)
        }
        var referencedCompletion: TradingCompletion? = null
        batch.completion?.let {
            val target = numberKey(COMPLETION_DATA, batch.ordinal)
            val value =
                if (ownerProof != null || it.admission === batch.admission || canReferenceAdmission(it.admission)) {
                    referencedCompletion = it
                    codec.encodeReferencedCompletion(it)
                } else {
                    codec.encodeCompletion(it)
                }
            put(target, value)
            put(numberKey(COMPLETION_INDEX, it.admission.sequence), target)
        }
        batch.preparation?.let {
            val target = numberKey(PREPARATION_DATA, batch.ordinal)
            put(target, codec.encodePreparation(it))
            put(key(PREPARATION_INDEX, it.result.opening.preparationId), target)
        }
        batch.reservations.forEachIndexed { index, reservation ->
            val sequence =
                ownerProof?.reservationSequences?.get(index) ?: (batch.admission ?: referencedCompletion?.admission)
                    ?.takeIf {
                        it.candidate.order.marketId == reservation.marketId && it.candidate.order.orderId == reservation.orderId
                    }?.sequence ?: run {
                    val target =
                        checkNotNull(read(key(ADMISSION_INDEX, reservation.marketId.value, reservation.orderId.value))) {
                            "reservation history has no admission"
                        }
                    check(target.size == 9 && target[0] == ADMISSION_DATA) { "invalid reservation admission index" }
                    ByteBuffer.wrap(target, 1, Long.SIZE_BYTES).long.also { check(it > 0) }
                }
            check(sequence > 0) { "reservation history admission sequence must be positive" }
            put(numberKey(RESERVATION_DATA, sequence), codec.encodeReservation(reservation))
        }
        batch.ledgerTransactions.forEachIndexed { index, transaction ->
            val target = numberKey(TRANSACTION_DATA, batch.ordinal, index.toLong())
            put(target, codec.encodeTransaction(transaction))
            put(key(TRANSACTION_INDEX, transaction.ledgerTransactionId), target)
            put(key(SOURCE_INDEX, transaction.sourceEventId), target)
        }
        put(byteArrayOf(METADATA), ByteBuffer.allocate(Long.SIZE_BYTES).putLong(batch.ordinal).array())
        return HistoryWrite(batch.ordinal, puts, encodedBytes)
    }
}
