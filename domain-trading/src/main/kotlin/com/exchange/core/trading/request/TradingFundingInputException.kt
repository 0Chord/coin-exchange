package com.exchange.core.trading.request

class TradingFundingInputException(
    val reason: TradingFundingRejection,
) : IllegalArgumentException(reason.name)
