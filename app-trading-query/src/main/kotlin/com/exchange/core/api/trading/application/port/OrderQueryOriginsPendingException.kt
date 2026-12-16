package com.exchange.core.api.trading.application.port

/** 접수 원문을 먼저 가져온 뒤 같은 매칭 원문을 다시 적용한다. 조회 주문을 추정해 만들지 않는다. */
class OrderQueryOriginsPendingException(
    val admissionSequence: Long,
) : RuntimeException("matching result requires admission $admissionSequence")
