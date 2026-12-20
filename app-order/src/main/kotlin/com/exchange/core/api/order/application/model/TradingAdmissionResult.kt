package com.exchange.core.api.order.application.model

import com.exchange.core.trading.admission.OrderAdmissionResult

/** 전송 수용, 엔진의 최초 판단, 결과 미확인을 구분하는 애플리케이션 결과다. */
sealed interface TradingAdmissionResult {
    data class Accepted(
        val sequence: Long,
    ) : TradingAdmissionResult

    data class Rejected(
        val reason: String,
        val insufficientBalance: OrderAdmissionResult.InsufficientBalance? = null,
    ) : TradingAdmissionResult

    data class InvalidInput(
        val reason: String,
    ) : TradingAdmissionResult

    data class NotSubmitted(
        val reason: String,
        val overloaded: Boolean = false,
    ) : TradingAdmissionResult

    data class Unknown(
        val reason: String,
        val timedOut: Boolean = false,
    ) : TradingAdmissionResult
}
