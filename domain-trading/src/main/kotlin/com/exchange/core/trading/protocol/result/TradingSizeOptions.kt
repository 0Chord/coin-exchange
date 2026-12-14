package com.exchange.core.trading.protocol.result

/** 기존 비교 도구의 JVM 옵션이다. 계산 방법만 달라지고 전송 한도에 청구하는 바이트는 같다. */
internal object TradingSizeOptions {
    val cachePostingLengths = java.lang.Boolean.getBoolean("exchange.benchmark.ledger-cache-posting-lengths")
    val measureIdWithoutString = java.lang.Boolean.getBoolean("exchange.benchmark.result-id-size-without-string")
}
