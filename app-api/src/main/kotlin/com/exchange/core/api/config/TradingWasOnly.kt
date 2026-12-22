package com.exchange.core.api.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty

@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty(name = [MARKET_DATA_DELIVERY_ONLY], havingValue = "false", matchIfMissing = true)
internal annotation class TradingWasOnly
