package com.exchange.core.api.ledger.application.port

/** DB 오류만으로 지급 성공 여부를 판단하지 않는다. 같은 준비 ID로 다시 확인해야 한다. */
class OpeningBalanceUnconfirmedException(
    cause: Throwable,
) : IllegalStateException("준비 결과를 확인하지 못했습니다. 같은 준비 ID로 다시 확인하세요", cause)
