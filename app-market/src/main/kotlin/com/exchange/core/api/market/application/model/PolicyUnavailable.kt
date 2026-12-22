package com.exchange.core.api.market.application.model

class PolicyUnavailable(
    cause: Throwable,
) : RuntimeException("POLICY_STORE_UNAVAILABLE", cause)
