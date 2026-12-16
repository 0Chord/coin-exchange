package com.exchange.core.api.trading.application.port

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict

interface OrderQueryRecoveryListener : AutoCloseable {
    val verdict: OrderQueryRecoveryVerdict

    fun publish(
        verdict: OrderQueryRecoveryVerdict,
        fundsLeadershipTermId: Long? = null,
    )
}
