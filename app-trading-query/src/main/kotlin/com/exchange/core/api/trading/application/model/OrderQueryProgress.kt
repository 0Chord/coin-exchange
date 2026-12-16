package com.exchange.core.api.trading.application.model

import java.time.Instant

data class OrderQueryProgress(
    val lifecycle: OrderQueryLifecycle,
    val appliedRevision: Long,
    val observedRevision: Long,
    val coveredAdmissionSequence: Long,
    val updatedAt: Instant,
) {
    val freshness: OrderQueryFreshness
        get() = if (observedRevision == appliedRevision) OrderQueryFreshness.CAUGHT_UP else OrderQueryFreshness.LAGGING

    init {
        require(appliedRevision >= 0 && observedRevision >= appliedRevision && coveredAdmissionSequence >= 0)
    }
}
