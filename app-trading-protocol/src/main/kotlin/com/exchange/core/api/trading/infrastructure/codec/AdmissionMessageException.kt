package com.exchange.core.api.trading.infrastructure.codec

/** 메시지를 해석할 수 없을 때 발생한다. 접수 코어의 업무 거절·내부 오류와 구분한다. */
class AdmissionMessageException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)
