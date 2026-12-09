package com.exchange.core.fee

import com.exchange.core.common.Amount

/** 이번 체결에서 청구하는 최소 단위 금액과 같은 주문의 다음 체결로 이월할 나머지. */
data class TradingFeeCalculation(
    val actualFeeAmount: Amount,
    val remainder: FeeRemainder,
)
