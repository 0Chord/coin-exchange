package com.exchange.core.ledger.opening

/** 기존 잔고나 거래 이력이 있어 새로 개시할 수 없다. */
class OpeningBalanceConflictException(
    message: String,
) : IllegalStateException(message)
