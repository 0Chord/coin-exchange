package com.exchange.core.ledger.opening

/** 같은 준비 ID로 사용자, 자산 또는 금액이 다른 지급을 요청했다. */
class OpeningBalanceRequestConflictException(
    message: String,
) : IllegalStateException(message)
