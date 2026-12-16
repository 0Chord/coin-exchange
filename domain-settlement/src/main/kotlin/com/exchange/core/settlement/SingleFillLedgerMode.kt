package com.exchange.core.settlement

/** 수수료를 분개 없이 증명할 수 없으면 항상 원장을 즉시 생성한다. */
enum class SingleFillLedgerMode {
    MATERIALIZE,
    VERIFY_FEE,
    DEFER,
}
