package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.trading.policy.PolicyCodec
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream

/** 생략 가능한 필드의 wire 기본값을 실제 주문 입력으로 오인하지 않는다. */
internal fun requireOrderInputFields(
    orderType: OrderType,
    side: Side,
    hasPrice: Boolean,
    hasQuantity: Boolean,
    hasQuoteBudget: Boolean,
) {
    val valid =
        when (orderType) {
            OrderType.LIMIT -> {
                hasPrice && hasQuantity && !hasQuoteBudget
            }

            OrderType.MARKET -> {
                !hasPrice &&
                    when (side) {
                        Side.BUY -> !hasQuantity && hasQuoteBudget
                        Side.SELL -> hasQuantity && !hasQuoteBudget
                    }
            }
        }
    require(valid) { "order fields do not match its type and side" }
}

internal fun CodedInputStream.skipInitialRules() {
    val length = readNonNegativeCode("initial order rules length", minimum = 1)
    require(length <= PolicyCodec.MAX_INITIAL_RULE_BYTES)
    skipRawBytes(length)
}

/** 원본 길이와 값의 범위를 확인해 int32 변환 과정에서 상위 비트가 잘리지 않도록 한다. */
internal fun CodedInputStream.readNonNegativeCode(
    field: String = "numeric code",
    minimum: Long = 0L,
): Int {
    val start = totalBytesRead
    val code = readUInt64()
    require(code in minimum..Int.MAX_VALUE.toLong()) { "$field exceeds int32" }
    require(totalBytesRead - start == CodedOutputStream.computeUInt64SizeNoTag(code)) { "non-canonical $field" }
    return code.toInt()
}
