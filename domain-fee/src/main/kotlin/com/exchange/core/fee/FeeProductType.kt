package com.exchange.core.fee

/** 거래 수수료 정책을 구분하는 상품 종류. */
enum class FeeProductType {
    SPOT,
    PERPETUAL_FUTURES,
    DATED_FUTURES,
}
