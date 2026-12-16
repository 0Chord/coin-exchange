package com.exchange.core.api.trading.infrastructure.history.storage

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.COMPLETION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.COMPLETION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.METADATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.PREPARATION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.PREPARATION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.REQUEST_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.REQUEST_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.RESERVATION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.SNAPSHOT_WRITTEN_BYTES
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.SOURCE_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.TRANSACTION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.TRANSACTION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.key
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.numberKey
import com.exchange.core.trading.history.AdmissionRecord
import org.rocksdb.RocksDB
import java.nio.ByteBuffer

internal class HistorySnapshotValidator(
    private val database: RocksDB,
    private val codec: TradingHistoryCodec,
) {
    fun validateSnapshotKey(
        key: ByteArray,
        value: ByteArray,
    ) {
        when (key[0]) {
            REQUEST_DATA, ADMISSION_DATA, COMPLETION_DATA, PREPARATION_DATA, RESERVATION_DATA, COMPLETION_INDEX -> {
                check(key.size == 9 && ByteBuffer.wrap(key, 1, Long.SIZE_BYTES).long > 0) { "invalid history snapshot numeric key" }
            }

            TRANSACTION_DATA -> {
                check(
                    key.size == 17 && ByteBuffer.wrap(key, 1, Long.SIZE_BYTES).long > 0 &&
                        ByteBuffer.wrap(key, 9, Long.SIZE_BYTES).long >= 0,
                ) { "invalid history snapshot transaction key" }
            }

            REQUEST_INDEX, ADMISSION_INDEX, PREPARATION_INDEX, TRANSACTION_INDEX, SOURCE_INDEX -> {
                val fields = if (key[0] == REQUEST_INDEX || key[0] == ADMISSION_INDEX) 2 else 1
                val buffer = ByteBuffer.wrap(key).position(1)
                repeat(fields) {
                    check(buffer.remaining() >= Int.SIZE_BYTES) { "truncated history snapshot string key" }
                    val characters = buffer.int
                    check(characters > 0 && characters <= buffer.remaining() / Char.SIZE_BYTES) { "invalid history snapshot string length" }
                    buffer.position(buffer.position() + characters * Char.SIZE_BYTES)
                }
                check(!buffer.hasRemaining()) { "trailing history snapshot key bytes" }
            }

            METADATA, SNAPSHOT_WRITTEN_BYTES -> {
                check(key.size == 1 && value.size == Long.SIZE_BYTES) { "invalid history snapshot metadata" }
            }

            else -> {
                error("unknown history snapshot key prefix")
            }
        }
    }

    fun validateSnapshotRow(
        rowKey: ByteArray,
        value: ByteArray,
        ordinal: Long,
    ) {
        when (rowKey[0]) {
            REQUEST_DATA -> {
                check(rowNumber(rowKey) <= ordinal) { "history snapshot request ordinal is ahead" }
                requireIndex(rowKey, requestIndex(value))
            }

            ADMISSION_DATA -> {
                val record = codec.decodeAdmission(value)
                check(rowNumber(rowKey) == record.sequence) { "history snapshot admission sequence mismatch" }
                requireIndex(rowKey, admissionIndex(record))
            }

            COMPLETION_DATA -> {
                check(rowNumber(rowKey) <= ordinal) { "history snapshot completion ordinal is ahead" }
                requireIndex(rowKey, completionIndex(value))
            }

            PREPARATION_DATA -> {
                check(rowNumber(rowKey) <= ordinal) { "history snapshot preparation ordinal is ahead" }
                requireIndex(rowKey, preparationIndex(value))
            }

            RESERVATION_DATA -> {
                val reservation = codec.decodeReservation(value)
                val order = admission(rowNumber(rowKey)).candidate.order
                check(order.marketId == reservation.marketId && order.orderId == reservation.orderId) {
                    "history snapshot reservation mismatch"
                }
            }

            TRANSACTION_DATA -> {
                check(rowNumber(rowKey) <= ordinal) { "history snapshot transaction ordinal is ahead" }
                val transaction = codec.decodeTransaction(value)
                requireIndex(rowKey, key(TRANSACTION_INDEX, transaction.ledgerTransactionId))
                requireIndex(rowKey, key(SOURCE_INDEX, transaction.sourceEventId))
            }

            REQUEST_INDEX, ADMISSION_INDEX, COMPLETION_INDEX, PREPARATION_INDEX, TRANSACTION_INDEX, SOURCE_INDEX -> {
                validateIndexTarget(rowKey, value)
            }

            METADATA -> {
                check(ByteBuffer.wrap(value).long == ordinal) { "history snapshot metadata mismatch" }
            }

            else -> {
                error("unknown history snapshot stored key")
            }
        }
    }

    private fun requireIndex(
        rowKey: ByteArray,
        index: ByteArray,
    ) {
        check(database.get(index)?.contentEquals(rowKey) == true) { "history snapshot data/index mismatch" }
    }

    private fun validateIndexTarget(
        rowKey: ByteArray,
        value: ByteArray,
    ) {
        val prefix =
            when (rowKey[0]) {
                REQUEST_INDEX -> REQUEST_DATA
                ADMISSION_INDEX -> ADMISSION_DATA
                COMPLETION_INDEX -> COMPLETION_DATA
                PREPARATION_INDEX -> PREPARATION_DATA
                TRANSACTION_INDEX, SOURCE_INDEX -> TRANSACTION_DATA
                else -> error("unknown history snapshot stored key")
            }
        val targetKeySize = if (prefix == TRANSACTION_DATA) 17 else 9
        check(value.size == targetKeySize && value[0] == prefix) { "invalid history snapshot index" }
        val target = checkNotNull(database.get(value)) { "history snapshot index target is missing" }
        val expected =
            when (rowKey[0]) {
                REQUEST_INDEX -> requestIndex(target)
                ADMISSION_INDEX -> admissionIndex(codec.decodeAdmission(target))
                COMPLETION_INDEX -> completionIndex(target)
                PREPARATION_INDEX -> preparationIndex(target)
                TRANSACTION_INDEX -> key(TRANSACTION_INDEX, codec.decodeTransaction(target).ledgerTransactionId)
                SOURCE_INDEX -> key(SOURCE_INDEX, codec.decodeTransaction(target).sourceEventId)
                else -> error("unknown history snapshot stored key")
            }
        check(rowKey.contentEquals(expected)) { "history snapshot index identity mismatch" }
    }

    private fun rowNumber(rowKey: ByteArray): Long = ByteBuffer.wrap(rowKey, 1, Long.SIZE_BYTES).long

    private fun admission(sequence: Long): AdmissionRecord =
        codec.decodeAdmission(
            checkNotNull(database.get(numberKey(ADMISSION_DATA, sequence))) { "history snapshot admission is missing" },
        )

    private fun requestIndex(value: ByteArray): ByteArray {
        val request = codec.decodeStoredRequest(value, ::admission)
        return key(REQUEST_INDEX, request.order.userId.value, request.requestId)
    }

    private fun admissionIndex(record: AdmissionRecord): ByteArray {
        val order = record.candidate.order
        return key(ADMISSION_INDEX, order.marketId.value, order.orderId.value)
    }

    private fun completionIndex(value: ByteArray): ByteArray =
        numberKey(COMPLETION_INDEX, codec.decodeStoredCompletion(value, ::admission).admission.sequence)

    private fun preparationIndex(value: ByteArray): ByteArray =
        key(
            PREPARATION_INDEX,
            codec
                .decodePreparation(value)
                .result.opening.preparationId,
        )
}
