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
}
