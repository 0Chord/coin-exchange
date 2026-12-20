package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.infrastructure.cli.MarketRegistrationCommand

/** 기존 실행 스크립트의 JVM 진입점. */
fun main(args: Array<String>) = MarketRegistrationCommand.run(args)
