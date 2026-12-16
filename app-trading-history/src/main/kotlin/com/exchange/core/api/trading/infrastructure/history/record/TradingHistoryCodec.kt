package com.exchange.core.api.trading.infrastructure.history.record

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.order.OrderType
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryValues
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.zip.CRC32C

/** 버전과 크기 한도가 있는 값을 사용한다. JVM 직렬화나 생성자 우회는 사용하지 않는다. */
internal class TradingHistoryCodec(
    private val maximumValueBytes: Int,
) {
    init {
        require(maximumValueBytes in 1_024..64 * 1_024 * 1_024)
    }

    fun encodeRequest(value: AdmissionRequestRecord): ByteArray {
        if (value.order.expiresAtEpochMillis == null) return encode(REQUEST) { request(value) }
        require(value.result is AdmissionDecision.Rejected) { "GTD admissions require the split trading engine" }
        return encode(REQUEST, GTD_REJECTION_VERSION) { request(value) }
    }

    fun decodeRequest(bytes: ByteArray): AdmissionRequestRecord = decode(bytes, REQUEST) { request() }

    fun encodeReferencedRequest(value: AdmissionRequestRecord): ByteArray =
        encode(7, 1) {
            val accepted = value.result as? AdmissionDecision.Accepted ?: error("referenced request must be accepted")
            val candidate = accepted.record.candidate
            check(accepted.record.sequence > 0)
            check(
                value.order == candidate.order &&
                    value.market == candidate.market &&
                    value.feePolicySnapshot == candidate.feePolicySnapshot,
            )
            check(value.ledgerTransactionId == candidate.reserveTransaction.ledgerTransactionId)
            check(value.occurredAt == candidate.reserveTransaction.occurredAt)
            text(value.requestId)
            out.writeLong(accepted.record.sequence)
        }

    fun decodeStoredRequest(
        bytes: ByteArray,
        admission: (Long) -> AdmissionRecord?,
    ): AdmissionRequestRecord =
        when (frameKind(bytes)) {
            REQUEST -> {
                decodeRequest(bytes)
            }

            7 -> {
                decode(bytes, 7) {
                    val requestId = text()
                    val record = referencedAdmission(admission)
                    val candidate = record.candidate
                    TradingHistoryValues.requestRecord(
                        requestId,
                        candidate.order,
                        candidate.market,
                        candidate.feePolicySnapshot,
                        candidate.reserveTransaction.ledgerTransactionId,
                        candidate.reserveTransaction.occurredAt,
                        AdmissionDecision.Accepted(record),
                    )
                }
            }

            else -> {
                error("unsupported stored request frame")
            }
        }

    fun encodeAdmission(value: AdmissionRecord): ByteArray = encode(2) { record(value) }

    fun decodeAdmission(bytes: ByteArray): AdmissionRecord = decode(bytes, 2) { record() }

    fun encodeCompletion(value: TradingCompletion): ByteArray = encode(3) { completion(value) }

    fun decodeCompletion(bytes: ByteArray): TradingCompletion = decode(bytes, 3) { completion() }

    fun encodeReferencedCompletion(value: TradingCompletion): ByteArray =
        encode(8) {
            check(value.admission.sequence > 0)
            out.writeLong(value.admission.sequence)
            completionDetails(value)
        }

    fun decodeStoredCompletion(
        bytes: ByteArray,
        admission: (Long) -> AdmissionRecord?,
    ): TradingCompletion =
        when (frameKind(bytes)) {
            3 -> decodeCompletion(bytes)
            8 -> decode(bytes, 8) { completion(referencedAdmission(admission)) }
            else -> error("unsupported stored completion frame")
        }

    fun encodePreparation(value: BalancePreparationRecord): ByteArray = encode(4, 1) { preparation(value) }

    fun decodePreparation(bytes: ByteArray): BalancePreparationRecord = decode(bytes, 4) { preparation() }

    fun encodeReservation(value: OrderReservation): ByteArray =
        encode(5, if (value.orderType == OrderType.LIMIT) 1 else VERSION) { reservation(value) }

    fun decodeReservation(bytes: ByteArray): OrderReservation = decode(bytes, 5) { reservation() }

    fun encodeTransaction(value: LedgerTransaction): ByteArray = encode(6, 1) { transaction(value) }

    fun decodeTransaction(bytes: ByteArray): LedgerTransaction = decode(bytes, 6) { transaction() }

    private fun frameKind(bytes: ByteArray): Int {
        check(bytes.size in FRAME_BYTES..maximumValueBytes) { "invalid history value length" }
        return DataInputStream(ByteArrayInputStream(bytes, 8, Int.SIZE_BYTES)).readInt()
    }

    private fun encode(
        kind: Int,
        version: Int = VERSION,
        write: HistoryRecordWriter.() -> Unit,
    ): ByteArray {
        val frame = HistoryFrameBuffer(maximumValueBytes)
        HistoryRecordWriter(DataOutputStream(frame), version).write()
        return frame.finish(kind, version)
    }

    private fun <T> decode(
        bytes: ByteArray,
        kind: Int,
        read: HistoryRecordReader.() -> T,
    ): T {
        check(bytes.size in FRAME_BYTES..maximumValueBytes) { "invalid history value length" }
        try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            check(input.readInt() == MAGIC) { "unsupported history frame" }
            val version = input.readInt()
            val lastVersion = if (kind == REQUEST) GTD_REJECTION_VERSION else VERSION
            check(version in 1..lastVersion && input.readInt() == kind) { "unsupported history frame" }
            if (kind == 4 || kind == 6 || kind == 7) check(version == 1) { "unsupported history frame version for its kind" }
            val length = input.readInt()
            check(length == bytes.size - FRAME_BYTES) { "invalid history payload length" }
            val crc = CRC32C().apply { update(bytes, HEADER_BYTES, length) }.value.toInt()
            input.skipNBytes(length.toLong())
            check(input.readInt() == crc) { "history payload checksum mismatch" }
            val body = ByteArrayInputStream(bytes, HEADER_BYTES, length)
            val result = HistoryRecordReader(DataInputStream(body), version).read()
            check(body.available() == 0) { "history payload has trailing fields" }
            return result
        } catch (error: Exception) {
            throw IllegalStateException("invalid trading history value", error)
        }
    }

    companion object {
        private const val REQUEST = 1
        const val GTD_REJECTION_VERSION = 3
        const val MAGIC = 0x54484831
        const val VERSION = 2
        const val HEADER_BYTES = 16
        const val FRAME_BYTES = HEADER_BYTES + Int.SIZE_BYTES
    }
}
