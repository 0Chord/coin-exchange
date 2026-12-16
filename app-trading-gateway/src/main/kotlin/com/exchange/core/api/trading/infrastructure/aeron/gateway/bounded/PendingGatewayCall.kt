package com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded

import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.HttpOrderRecoveryGate
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingReply
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

internal sealed class PendingGatewayCall<T>(
    val deadline: Long,
) {
    val result = CompletableFuture<T>()
    var correlation = 0L
    var bytes: ByteArray? = null
    var recoveryApproval: HttpOrderRecoveryGate.State? = null
    val terminal = AtomicBoolean()

    val isOrderOrCancellation: Boolean
        get() = this is Cancellation || (this is Control && command is BoundedTradingCommand.Admit)

    fun isExpired(): Boolean = System.nanoTime() - deadline >= 0

    class Control(
        val command: BoundedTradingCommand,
        deadline: Long,
    ) : PendingGatewayCall<BoundedTradingReply>(deadline)

    class Cancellation(
        val command: SplitOrderDeliveryCommand.Cancel,
        deadline: Long,
    ) : PendingGatewayCall<SplitOrderDeliveryReply>(deadline)
}
