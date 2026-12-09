package com.exchange.core.fee

/** 주문장에 먼저 대기하던 주문이 [MAKER]이고, 들어와 그 주문과 체결한 쪽이 [TAKER]다. */
enum class LiquidityRole {
    MAKER,
    TAKER,
}
