package com.exchange.core.trading.policy

data class PolicyReply(
    val status: String,
    val decision: PolicyDecision? = null,
) {
    val accepted: Boolean get() = status == "READY" || decision != null
}
