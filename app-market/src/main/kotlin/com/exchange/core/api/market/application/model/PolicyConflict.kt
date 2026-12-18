package com.exchange.core.api.market.application.model

class PolicyConflict(
    val code: String,
) : RuntimeException(code)
