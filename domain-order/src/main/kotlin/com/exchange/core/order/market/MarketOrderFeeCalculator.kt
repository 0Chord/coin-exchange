package com.exchange.core.order.market

import com.exchange.core.common.Amount
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.TradingFeeCalculator

private val tradingFeeCalculator = TradingFeeCalculator()

/** 고정한 taker 요율로 누적 체결 대금의 실제 청구액을 계산한다. 마지막 소수 나머지는 올리지 않는다. */
fun calculateMarketOrderFee(
    totalQuoteAmount: Amount,
    takerFeePartsPerMillion: Long,
): Amount = tradingFeeCalculator.calculateFee(totalQuoteAmount, FeeRate(takerFeePartsPerMillion))
