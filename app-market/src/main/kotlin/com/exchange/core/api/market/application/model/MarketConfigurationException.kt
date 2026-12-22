package com.exchange.core.api.market.application.model

/** 입력 원문·DB 자격정보·하위 예외를 외부 경계로 운반하지 않는다. */
class MarketConfigurationException(
    val code: MarketConfigurationError,
    val stage: String,
    val configVersion: Long? = null,
) : RuntimeException("${code.name} stage=$stage" + (configVersion?.let { " configVersion=$it" } ?: ""))
