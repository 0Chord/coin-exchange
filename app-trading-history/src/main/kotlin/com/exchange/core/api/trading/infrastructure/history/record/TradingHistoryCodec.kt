package com.exchange.core.api.trading.infrastructure.history.record

import com.exchange.core.fee.FeeTier
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.market.MarketDefinition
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
        val expires = value.order.expiresAtEpochMillis != null
        require(!expires || value.result is AdmissionDecision.Rejected) { "GTD admissions require the split trading engine" }
        val version =
            when {
                !expires -> marketVersion(value.market)
                value.market.rules.isConfigured -> RULES_GTD_REJECTION_VERSION
                value.market.rules.isFixed -> GTD_REJECTION_VERSION
                else -> error("published rules require a stamped order")
            }
        return encode(REQUEST, version) { request(value) }
    }

    fun decodeRequest(bytes: ByteArray): AdmissionRequestRecord = decode(bytes, REQUEST) { request() }

    fun encodeReferencedRequest(value: AdmissionRequestRecord): ByteArray =
        encode(REFERENCED_REQUEST, marketVersion(value.market, fixedVersion = 1)) {
            val accepted = value.result as? AdmissionDecision.Accepted ?: error("referenced request must be accepted")
            val candidate = accepted.record.candidate
            check(
                value.order == candidate.order &&
                    value.market == candidate.market &&
                    value.feePolicySnapshot == candidate.feePolicySnapshot,
            )
            check(value.ledgerTransactionId == candidate.reserveTransaction.ledgerTransactionId)
            check(value.occurredAt == candidate.reserveTransaction.occurredAt)
            text(value.requestId)
            referencedAdmission(accepted.record)
        }

    fun decodeStoredRequest(
        bytes: ByteArray,
        admission: (Long) -> AdmissionRecord?,
    ): AdmissionRequestRecord =
        when (frameKind(bytes)) {
            REQUEST -> {
                decodeRequest(bytes)
            }

            REFERENCED_REQUEST -> {
                decode(bytes, REFERENCED_REQUEST) {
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

    fun encodeAdmission(value: AdmissionRecord): ByteArray = encode(ADMISSION, marketVersion(value.candidate.market)) { record(value) }

    fun decodeAdmission(bytes: ByteArray): AdmissionRecord = decode(bytes, ADMISSION) { record() }

    fun encodeCompletion(value: TradingCompletion): ByteArray =
        encode(COMPLETION, marketVersion(value.admission.candidate.market)) { completion(value) }

    fun decodeCompletion(bytes: ByteArray): TradingCompletion = decode(bytes, COMPLETION) { completion() }

    fun encodeReferencedCompletion(value: TradingCompletion): ByteArray =
        encode(REFERENCED_COMPLETION, marketVersion(value.admission.candidate.market)) {
            referencedAdmission(value.admission)
            completionDetails(value)
        }

    fun decodeStoredCompletion(
        bytes: ByteArray,
        admission: (Long) -> AdmissionRecord?,
    ): TradingCompletion =
        when (frameKind(bytes)) {
            COMPLETION -> decodeCompletion(bytes)
            REFERENCED_COMPLETION -> decode(bytes, REFERENCED_COMPLETION) { completion(referencedAdmission(admission)) }
            else -> error("unsupported stored completion frame")
        }

    fun encodePreparation(value: BalancePreparationRecord): ByteArray = encode(PREPARATION, 1) { preparation(value) }

    fun decodePreparation(bytes: ByteArray): BalancePreparationRecord = decode(bytes, PREPARATION) { preparation() }

    fun encodeReservation(value: OrderReservation): ByteArray {
        val version =
            when {
                value.feePolicySnapshot.feeTier !in FeeTier.entries -> PUBLISHED_TIER_VERSION
                value.orderType == OrderType.LIMIT -> 1
                else -> MARKET_ORDER_VERSION
            }
        return encode(RESERVATION, version) { reservation(value) }
    }

    fun decodeReservation(bytes: ByteArray): OrderReservation = decode(bytes, RESERVATION) { reservation() }

    fun encodeTransaction(value: LedgerTransaction): ByteArray = encode(TRANSACTION, 1) { transaction(value) }

    fun decodeTransaction(bytes: ByteArray): LedgerTransaction = decode(bytes, TRANSACTION) { transaction() }

    private fun marketVersion(
        market: MarketDefinition,
        fixedVersion: Int = MARKET_ORDER_VERSION,
    ): Int =
        when {
            market.rules.isFixed -> fixedVersion
            market.rules.isConfigured -> RULES_VERSION
            else -> error("published rules require a stamped order")
        }

    private fun supportedVersion(
        kind: Int,
        version: Int,
    ): Boolean =
        when (kind) {
            REQUEST -> {
                version in 1..GTD_REJECTION_VERSION || hasRules(version)
            }

            ADMISSION, COMPLETION, REFERENCED_COMPLETION -> {
                version in 1..MARKET_ORDER_VERSION || version == RULES_VERSION
            }

            REFERENCED_REQUEST -> {
                version == 1 || version == RULES_VERSION
            }

            PREPARATION, TRANSACTION -> {
                version == 1
            }

            RESERVATION -> {
                version in 1..MARKET_ORDER_VERSION || version == PUBLISHED_TIER_VERSION
            }

            else -> {
                false
            }
        }

    private fun frameKind(bytes: ByteArray): Int {
        check(bytes.size in FRAME_BYTES..maximumValueBytes) { "invalid history value length" }
        return DataInputStream(ByteArrayInputStream(bytes, 8, Int.SIZE_BYTES)).readInt()
    }

    private fun encode(
        kind: Int,
        version: Int,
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
            check(supportedVersion(kind, version) && input.readInt() == kind) { "unsupported history frame" }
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
        private const val ADMISSION = 2
        private const val COMPLETION = 3
        private const val PREPARATION = 4
        private const val RESERVATION = 5
        private const val TRANSACTION = 6
        private const val REFERENCED_REQUEST = 7
        private const val REFERENCED_COMPLETION = 8
        const val MAGIC = 0x54484831
        private const val MARKET_ORDER_VERSION = 2
        private const val GTD_REJECTION_VERSION = 3
        const val PUBLISHED_TIER_VERSION = 6
        private const val RULES_VERSION = 7
        private const val RULES_GTD_REJECTION_VERSION = 8
        const val HEADER_BYTES = 16
        const val FRAME_BYTES = HEADER_BYTES + Int.SIZE_BYTES

        fun hasRules(version: Int): Boolean = version == RULES_VERSION || version == RULES_GTD_REJECTION_VERSION

        fun hasExpiry(version: Int): Boolean = version == GTD_REJECTION_VERSION || version == RULES_GTD_REJECTION_VERSION
    }
}
