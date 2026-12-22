package com.exchange.core.trading.matching

import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.matching.engine.MakerFill
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.matching.event.LimitFokTerminated
import com.exchange.core.matching.event.LimitIocTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect

internal inline fun effects(
    input: FundsOrderDispatch,
    plan: SubmitOrderPlan,
    originFor: (OrderId) -> FundsOrderDispatch?,
): List<MatchingOrderEffect> {
    var remaining = input.order.quantity?.value
    if (plan.fills.isEmpty()) return java.util.List.of(takerEffect(input, plan, remaining))
    if (plan.fills.size == 1) {
        val fill = plan.fills[0]
        val maker = makerEffect(checkNotNull(originFor(fill.orderId)), fill)
        val after = remaining?.let { Math.subtractExact(it, fill.filledQuantity.value) }
        return java.util.List.of(takerEffect(input, plan, after), maker)
    }
    val effects = ArrayDeque<MatchingOrderEffect>(plan.fills.size + 1)
    for (fill in plan.fills) {
        effects.addLast(makerEffect(checkNotNull(originFor(fill.orderId)), fill))
        remaining = remaining?.let { Math.subtractExact(it, fill.filledQuantity.value) }
    }
    effects.addFirst(takerEffect(input, plan, remaining))
    return effects
}

private fun makerEffect(
    origin: FundsOrderDispatch,
    fill: MakerFill,
): MatchingOrderEffect {
    check(
        origin.order.userId == fill.userId && origin.order.side == fill.side && origin.order.price == fill.price &&
            origin.order.quantity == fill.originalQuantity,
    )
    val after = Math.subtractExact(fill.remainingQuantity.value, fill.filledQuantity.value)
    return MatchingOrderEffect(
        origin,
        fill.remainingQuantity,
        Quantity(after),
        if (after == 0L) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING,
    )
}

private fun takerEffect(
    input: FundsOrderDispatch,
    plan: SubmitOrderPlan,
    remaining: Long?,
): MatchingOrderEffect =
    MatchingOrderEffect(
        input,
        input.order.quantity,
        remaining?.let(::Quantity),
        when (plan.events.lastOrNull()) {
            is MarketOrderTerminated -> MatchingOrderDisposition.MARKET_TERMINATED
            is LimitIocTerminated -> MatchingOrderDisposition.IOC_TERMINATED
            is LimitFokTerminated -> MatchingOrderDisposition.FOK_TERMINATED
            else -> if (remaining == 0L) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING
        },
    )
