package com.exchange.core.trading.protocol

import com.exchange.core.order.Side
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext

internal object MatchingEffectValidation {
    fun requireEffects(
        manifest: TradingClusterManifest,
        context: TradingMarketContext,
        inputStream: FundsDispatchStream,
        result: MatchingResultEnvelope,
        inputContractVersion: Int,
        active: ValidatedRestingOrders?,
    ) {
        val effects = result.effects
        require(effects.isNotEmpty()) { "missing taker effect" }
        val taker = effects.first().origin
        if (active == null) {
            require(taker == result.input) { "result taker effect differs" }
        } else {
            check(taker === result.input) { "prepared taker origin differs" }
        }
        requireDistinctOrders(effects)
        for (index in effects.indices) {
            val effect = effects[index]
            val origin = effect.origin
            require(!origin.isCancellation) { "submit effect must contain an admission origin" }
            if (index > 0 && active != null) {
                check(active[inputStream.marketId, effect.orderId] === origin) { "prepared maker origin differs" }
            } else if (index > 0) {
                MatchingInputValidation.requireValid(manifest, context, inputStream, origin, inputContractVersion)
            }
            require(origin.stream == result.input.stream)
            validateEffectQuantity(context, effect)
        }
    }

    private fun requireDistinctOrders(effects: List<MatchingOrderEffect>) {
        if (effects.size == 1) return
        if (effects.size == 2) {
            require(effects[0].orderId != effects[1].orderId) { "duplicate result effect" }
            return
        }
        val seen = HashSet.newHashSet<String>(effects.size)
        for (effect in effects) {
            if (!seen.add(effect.orderId.value)) throw IllegalArgumentException("duplicate result effect")
        }
    }

    private fun validateEffectQuantity(
        context: TradingMarketContext,
        effect: MatchingOrderEffect,
    ) {
        val before = effect.beforeQuantity
        val after = effect.afterQuantity
        val order = effect.origin.order
        val quantity = order.quantity
        if (quantity == null) {
            require(before == null && after == null && order.side == Side.BUY)
            return
        }
        require(before != null && after != null && before.value > 0 && before <= quantity)
        require(after <= before)
        context.market.requireQuantityUnits(before)
        context.market.requireQuantityUnits(after)
    }
}
