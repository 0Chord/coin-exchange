package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

internal class OrderDispatchStream(
    val identity: FundsDispatchStream,
) {
    var cursor: Long? = 1
    var issued = 0L
    var confirmed = 0L
    var epoch = 0L
    var retryAt: Long? = null
    var busyDelay = 0L
    var probeThrough: Long? = null
    var gapRecovery = false
    var failure: String? = null
    var batch: List<FundsOrderDispatch> = emptyList()
    var batchIndex = 0
    var batchNext: Long? = null
    var pendingAck: FundsMatchingAppliedAck? = null
    var ackCount = 0
    var ackSince = 0L

    fun advanceBatch(entryCount: Int) {
        batchIndex += entryCount
        if (batchIndex == batch.size) {
            cursor = batchNext
            batch = emptyList()
            batchIndex = 0
        }
    }

    fun confirm(through: Long) {
        confirmed = maxOf(confirmed, through)
        if (pendingAck?.through?.let { it <= confirmed } == true) clearPendingAck()
    }

    fun clearPendingAck() {
        pendingAck = null
        ackCount = 0
        ackSince = 0
    }
}
