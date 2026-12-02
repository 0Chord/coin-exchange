package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import java.util.Base64

/** 리더/프로세스 재시작에서도 유지하는 128-bit 업무 이력 식별자. 여기서 난수를 만들지 않는다. */
data class ClusterLineage(
    val high: Long,
    val low: Long,
)

data class RequestToken(
    val userId: UserId,
    val channel: Int,
    val epoch: Long,
    val sequence: Long,
) {
    init {
        require(channel >= 0 && epoch > 0 && sequence > 0) { "invalid request token" }
        require(tradingTextBytes(userId.value) in 1..MAX_TRADING_TEXT_BYTES && ':' !in userId.value)
    }
}

data class OrderIntent(
    val marketId: MarketId,
    val expectedConfigurationVersion: Long,
    val side: Side,
    val orderType: OrderType,
    val timeInForce: TimeInForce,
    val price: Price?,
    val quantity: Quantity?,
    val quoteBudget: Amount? = null,
    val expiresAtEpochMillis: Long? = null,
) {
    init {
        require(expectedConfigurationVersion > 0)
        require((timeInForce == TimeInForce.GTD) == (expiresAtEpochMillis != null)) { "GTD expiration differs from order policy" }
        require(expiresAtEpochMillis == null || orderType == OrderType.LIMIT) { "GTD requires a limit order" }
        require(tradingTextBytes(marketId.value) in 1..MAX_TRADING_TEXT_BYTES)
    }
}

enum class AdmissionCode { ACCEPTED, REJECTED }

/** 금융 후보/원장/과거 Balance를 참조하지 않는 최초 응답. */
data class AdmissionReceipt(
    val code: AdmissionCode,
    val orderId: OrderId? = null,
    val admissionSequence: Long? = null,
    val marketAdmissionSequence: Long? = null,
    val insufficientBalance: OrderAdmissionResult.InsufficientBalance? = null,
    val reason: OrderAdmissionResult.Reason? = null,
) {
    init {
        when (code) {
            AdmissionCode.ACCEPTED -> {
                require(orderId != null && orderId.value.length <= 64 && orderId.value.all { it.code in 33..126 })
                require(admissionSequence != null && admissionSequence > 0)
                require(marketAdmissionSequence != null && marketAdmissionSequence > 0)
                require(reason == null && insufficientBalance == null)
            }

            AdmissionCode.REJECTED -> {
                require(orderId == null && admissionSequence == null && marketAdmissionSequence == null && reason != null)
                require((insufficientBalance != null) == (reason == OrderAdmissionResult.Reason.INSUFFICIENT_BALANCE))
                insufficientBalance?.let {
                    require(tradingTextBytes(it.assetId.value) in 1..MAX_TRADING_TEXT_BYTES)
                    require(it.required > it.available && it.shortfall.value == it.required.value - it.available.value)
                }
            }
        }
    }
}

/** 같은 승인 identity에서 나온 주문/예약 원장 ID. 외부 임의 문자열을 짝으로 받지 않는다. */
class AdmissionIdentifiers internal constructor(
    val orderId: OrderId,
    val reserveTransactionId: String,
)

/** 고정 길이 숫자를 그대로 encode한다. 시장 문자열 hash나 로컬 시각에 의존하지 않는다. */
object TradingIdentifiers {
    private const val ORDER_BODY_BYTES = 32
    private const val SETTLEMENT_BODY_BYTES = 38
    private val idEncoder = Base64.getUrlEncoder().withoutPadding()
    private val idBuffers = ThreadLocal.withInitial(::IdBuffers)

    private class IdBuffers {
        val orderSource = ByteArray(3 * Long.SIZE_BYTES)
        val orderEncoded = ByteArray(ORDER_BODY_BYTES)
        val settlementSource = ByteArray(3 * Long.SIZE_BYTES + Int.SIZE_BYTES)
        val settlementEncoded = ByteArray(2 + SETTLEMENT_BODY_BYTES)
    }

    /** source lineage와 전역 취소 순번의 192-bit 고정폭 표현이다. */
    fun cancel(
        lineage: ClusterLineage,
        cancelSequence: Long,
    ): String {
        require(cancelSequence > 0)
        val bytes = ByteArray(24)
        writeLong(bytes, 0, lineage.high)
        writeLong(bytes, 8, lineage.low)
        writeLong(bytes, 16, cancelSequence)
        return "C2" +
            java.math
                .BigInteger(1, bytes)
                .toString(36)
                .padStart(38, '0')
    }

    internal fun cancelSequence(
        lineage: ClusterLineage,
        cancelId: String,
    ): Long {
        require(cancelId.length == 40 && cancelId.startsWith("C2"))
        val body = cancelId.substring(2)
        require(body.all { it in '0'..'9' || it in 'a'..'z' })
        val number = java.math.BigInteger(body, 36)
        val source = ByteArray(16)
        writeLong(source, 0, lineage.high)
        writeLong(source, 8, lineage.low)
        require(number.shiftRight(64) == java.math.BigInteger(1, source))
        val sequence =
            number
                .and(
                    java.math.BigInteger.ONE
                        .shiftLeft(64)
                        .subtract(java.math.BigInteger.ONE),
                ).longValueExact()
        require(sequence > 0 && cancel(lineage, sequence) == cancelId)
        return sequence
    }

    fun order(
        lineage: ClusterLineage,
        sequence: Long,
    ): OrderId = OrderId(id("O2", lineage, sequence))

    /** 검증할 때는 주문 ID 문자열을 다시 만들지 않고 기존 형식과 바이트 단위로 대조한다. */
    internal fun matchesOrder(
        orderId: OrderId,
        lineage: ClusterLineage,
        sequence: Long,
    ): Boolean {
        val value = orderId.value
        if (sequence <= 0 || value.length != 2 + ORDER_BODY_BYTES || !value.startsWith("O2")) return false
        val buffers = idBuffers.get()
        writeLong(buffers.orderSource, 0, lineage.high)
        writeLong(buffers.orderSource, 8, lineage.low)
        writeLong(buffers.orderSource, 16, sequence)
        idEncoder.encode(buffers.orderSource, buffers.orderEncoded)
        for (index in buffers.orderEncoded.indices) {
            if (value[index + 2].code != buffers.orderEncoded[index].toInt()) return false
        }
        return true
    }

    fun reserve(
        lineage: ClusterLineage,
        sequence: Long,
    ): String = id("R2", lineage, sequence)

    fun opening(
        lineage: ClusterLineage,
        sequence: Long,
    ): String = id("B2", lineage, sequence)

    fun admission(
        lineage: ClusterLineage,
        sequence: Long,
    ): AdmissionIdentifiers {
        val body = identityBody(lineage, sequence)
        return AdmissionIdentifiers(OrderId("O2$body"), "R2$body")
    }

    fun settlement(
        lineage: ClusterLineage,
        marketOrdinal: Int,
        engineSequence: Long,
    ): String {
        require(marketOrdinal >= 0 && engineSequence > 0)
        val buffers = idBuffers.get()
        val source = buffers.settlementSource
        writeLong(source, 0, lineage.high)
        writeLong(source, 8, lineage.low)
        for (index in 0..3) source[16 + index] = (marketOrdinal ushr (24 - index * 8)).toByte()
        writeLong(source, 20, engineSequence)

        val encoded = buffers.settlementEncoded
        val bodyBytes = idEncoder.encode(source, encoded)
        encoded.copyInto(encoded, destinationOffset = 2, endIndex = bodyBytes)
        encoded[0] = 'S'.code.toByte()
        encoded[1] = '2'.code.toByte()
        return String(encoded, 0, 2 + bodyBytes, Charsets.US_ASCII)
    }

    private fun id(
        kind: String,
        lineage: ClusterLineage,
        sequence: Long,
    ): String = kind + identityBody(lineage, sequence)

    private fun identityBody(
        lineage: ClusterLineage,
        sequence: Long,
    ): String {
        require(sequence > 0)
        val buffers = idBuffers.get()
        val bytes = buffers.orderSource
        writeLong(bytes, 0, lineage.high)
        writeLong(bytes, 8, lineage.low)
        writeLong(bytes, 16, sequence)
        idEncoder.encode(bytes, buffers.orderEncoded)
        return String(buffers.orderEncoded, Charsets.US_ASCII)
    }

    private fun writeLong(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (index in 0..7) bytes[offset + index] = (value ushr (56 - index * 8)).toByte()
    }
}

internal const val MAX_TRADING_TEXT_BYTES = 256

/** UTF-8 크기를 임시 바이트 배열 없이 구하며 잘못된 서로게이트/공백 식별자는 거절한다. */
internal fun tradingTextBytes(text: String): Int {
    require(text.isNotBlank() && '\u0000' !in text) { "invalid trading text" }
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val character = text[index++]
        bytes =
            Math.addExact(
                bytes,
                when {
                    character.code < 0x80 -> {
                        1
                    }

                    character.code < 0x800 -> {
                        2
                    }

                    Character.isHighSurrogate(character) -> {
                        require(index < text.length && Character.isLowSurrogate(text[index])) { "invalid trading text surrogate" }
                        index++
                        4
                    }

                    Character.isLowSurrogate(character) -> {
                        throw IllegalArgumentException("invalid trading text surrogate")
                    }

                    else -> {
                        3
                    }
                },
            )
    }
    return bytes
}
