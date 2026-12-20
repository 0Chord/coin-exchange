package com.exchange.core.api.trading.infrastructure.history.storage

import com.exchange.core.api.trading.infrastructure.history.record.TradingHistoryCodec
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.ADMISSION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.COMPLETION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.COMPLETION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.PREPARATION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.PREPARATION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.REQUEST_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.REQUEST_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.SOURCE_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.TRANSACTION_DATA
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.TRANSACTION_INDEX
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.key
import com.exchange.core.api.trading.infrastructure.history.storage.HistoryKeys.numberKey
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion

internal class HistoryReader(
    private val codec: TradingHistoryCodec,
    private val read: (ByteArray) -> ByteArray?,
    private val requireOperational: () -> Unit,
) {
    fun findRequest(
        userId: UserId,
        requestId: String,
    ): AdmissionRequestRecord? =
        indexed(key(REQUEST_INDEX, userId.value, requestId), REQUEST_DATA)?.let(::decodeRequest)?.also {
            check(it.order.userId == userId && it.requestId == requestId) { "history request index mismatch" }
        }

    fun findAdmission(
        marketId: MarketId,
        orderId: OrderId,
    ): AdmissionRecord? =
        indexed(key(ADMISSION_INDEX, marketId.value, orderId.value), ADMISSION_DATA)?.let(codec::decodeAdmission)?.also {
            check(it.candidate.order.marketId == marketId && it.candidate.order.orderId == orderId) { "history order index mismatch" }
        }

    fun findAdmission(sequence: Long): AdmissionRecord? {
        requireOperational()
        return if (sequence <= 0) {
            null
        } else {
            read(numberKey(ADMISSION_DATA, sequence))?.let(codec::decodeAdmission)?.also {
                check(it.sequence == sequence) { "history admission sequence mismatch" }
            }
        }
    }

    fun findCompletion(sequence: Long): TradingCompletion? {
        requireOperational()
        return if (sequence <= 0) {
            null
        } else {
            indexed(numberKey(COMPLETION_INDEX, sequence), COMPLETION_DATA)?.let(::decodeCompletion)?.also {
                check(it.admission.sequence == sequence) { "history completion sequence mismatch" }
            }
        }
    }

    fun findPreparation(preparationId: String): BalancePreparationRecord? =
        indexed(key(PREPARATION_INDEX, preparationId), PREPARATION_DATA)?.let(codec::decodePreparation)?.also {
            check(it.result.opening.preparationId == preparationId) { "history preparation index mismatch" }
        }

    fun containsTransactionId(id: String): Boolean =
        indexed(key(TRANSACTION_INDEX, id), TRANSACTION_DATA)?.let(codec::decodeTransaction)?.also {
            check(it.ledgerTransactionId == id) { "history transaction index mismatch" }
        } != null

    fun containsSourceEventId(id: String): Boolean =
        indexed(key(SOURCE_INDEX, id), TRANSACTION_DATA)?.let(codec::decodeTransaction)?.also {
            check(it.sourceEventId == id) { "history source event index mismatch" }
        } != null

    fun decodeRequest(bytes: ByteArray): AdmissionRequestRecord = codec.decodeStoredRequest(bytes) { findAdmission(it) }

    fun decodeCompletion(bytes: ByteArray): TradingCompletion = codec.decodeStoredCompletion(bytes) { findAdmission(it) }

    private fun indexed(
        index: ByteArray,
        prefix: Byte,
    ): ByteArray? {
        val target = read(index) ?: return null
        check(target.isNotEmpty() && target[0] == prefix && (target.size == 9 || target.size == 17)) { "invalid trading history index" }
        return checkNotNull(read(target)) { "trading history index points to missing data" }
    }
}
