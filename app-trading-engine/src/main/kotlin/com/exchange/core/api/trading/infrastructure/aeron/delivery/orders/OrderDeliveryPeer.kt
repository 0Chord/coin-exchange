package com.exchange.core.api.trading.infrastructure.aeron.delivery.orders

import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingServiceRole

internal class OrderDeliveryPeer(
    val endpoint: SplitOrderDeliveryEndpoint,
    val role: TradingServiceRole,
    val lineage: ClusterLineage,
) {
    var attempt: SplitOrderDeliveryConnectAttempt? = null
    var connection: SplitOrderDeliveryConnection? = null
    var openedAt = 0L
    var retryAt: Long? = null
    var lastKeepAlive = 0L
    var description: OrderDeliveryFrame? = null
    var verified = false
    var epoch = 0L
}
