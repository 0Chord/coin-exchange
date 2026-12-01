package com.exchange.core.api.trading.infrastructure.codec

import com.exchange.core.order.OrderType
import com.exchange.core.order.Side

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
