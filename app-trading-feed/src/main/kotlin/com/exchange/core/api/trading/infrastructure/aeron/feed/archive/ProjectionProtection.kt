package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryCut

interface ProjectionProtection {
    val cut: SplitRemoteRecoveryCut?

    fun projectionReady(
        fundsRead: SplitArchiveRead,
        matchingRead: SplitArchiveRead,
        ledgerThrough: Long,
    )

    fun suspendOrders(reason: OrderQueryRecoveryFailure)
}
