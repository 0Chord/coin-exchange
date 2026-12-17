package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.market.OrderPolicy
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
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

internal fun CodedInputStream.requirePolicyCode() {
    OrderPolicy.fromCode(readNonNegativeCode())
}

/** int32 파서가 상위 비트를 잘라 정상 정책이나 종료 사유로 읽기 전에 원본 길이까지 검사한다. */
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
