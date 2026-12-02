package com.exchange.core.api.matching.infrastructure.persistence

/**
 * DB에 저장할 matching event 종류.
 */
enum class MatchingEventType {
    /** maker와 taker 주문 수량이 실제로 체결된 event. */
    TRADE_EXECUTED,

    /** 즉시 체결되지 않은 주문 잔량이 book에 추가된 event. */
    ORDER_ENTERED_BOOK,

    /** 대기 주문이 소유자의 요청으로 book에서 제거된 event. */
    ORDER_CANCELLED,

    /** 주문 없음 또는 소유자 불일치로 취소하지 못한 event. */
    ORDER_CANCEL_REJECTED,

    /** 시장가 주문의 즉시 처리와 잔량 종료가 확정된 event. */
    MARKET_ORDER_TERMINATED,

    LIMIT_IOC_TERMINATED,
    LIMIT_FOK_TERMINATED,
}
