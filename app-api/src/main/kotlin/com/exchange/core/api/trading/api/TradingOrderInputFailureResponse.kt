package com.exchange.core.api.trading.api

/** JSON 해석·Bean Validation 단계에서는 유효한 요청 식별자가 아직 없을 수 있다. */
data class TradingOrderInputFailureResponse(
    val status: TradingOrderAdmissionStatus = TradingOrderAdmissionStatus.INVALID_INPUT,
    val reason: String = "INVALID_REQUEST",
)
