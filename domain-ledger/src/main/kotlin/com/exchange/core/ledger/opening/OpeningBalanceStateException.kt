package com.exchange.core.ledger.opening

/** 저장된 개시 기록이 불완전해 최초 지급 결과를 복원할 수 없다. */
class OpeningBalanceStateException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
