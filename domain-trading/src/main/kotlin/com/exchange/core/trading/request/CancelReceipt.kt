package com.exchange.core.trading.request

import com.exchange.core.common.OrderId

/** 최초 접수 응답이다. ACCEPTED는 매칭 종료나 예약 반환 완료가 아니다. */
data class CancelReceipt(
    val code: CancelCode,
    val cancelId: String? = null,
    val targetOrderId: OrderId? = null,
    val inputSequence: Long? = null,
    val reason: String? = null,
) {
    init {
        targetOrderId?.let { require(tradingTextBytes(it.value) in 1..MAX_TRADING_TEXT_BYTES) }
        when (code) {
            CancelCode.ACCEPTED -> {
                require(cancelId != null && cancelId.length == 40 && cancelId.startsWith("C2") && cancelId.all { it.code in 33..126 })
                require(targetOrderId != null && inputSequence != null && inputSequence > 0 && reason == null)
            }

            CancelCode.REJECTED -> {
                require(cancelId == null && inputSequence == null && reason != null && tradingTextBytes(reason) in 1..64)
            }
        }
    }
}
