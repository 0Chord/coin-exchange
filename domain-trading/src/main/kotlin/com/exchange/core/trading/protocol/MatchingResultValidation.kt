package com.exchange.core.trading.protocol

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.matching.event.MarketOrderTerminationReason
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.matching.result.MatchingResultValidator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.calculateMarketOrderFee
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingNotExecutedReason
import com.exchange.core.trading.protocol.result.MatchingOrderDisposition
import com.exchange.core.trading.protocol.result.MatchingOrderEffect
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext

internal object MatchingResultValidation {
    fun requirePrepared(
        validated: ValidatedDispatch,
        result: MatchingResultEnvelope,
        active: ValidatedRestingOrders,
    ) {
        check(result.input === validated.input) { "prepared result belongs to another dispatch" }
        val configuration = validated.configuration
        check(active.configuration === configuration)
        require(configuration.matches(result.stream))
        validateResult(
            configuration.manifest,
            configuration.resultStream(result.input.stream.marketId),
            configuration.stream(result.input.stream.marketId),
            configuration.context(result.input.stream.marketId),
            configuration.limits.maxResultEvents,
            configuration.limits.maxSingleResultBytes,
            result,
            configuration.inputContractVersion,
            active,
        )
    }

    fun requireResult(
        configuration: MatchingIntakeConfiguration,
        result: MatchingResultEnvelope,
    ) {
        require(configuration.matches(result.stream))
        requireResult(
            configuration.manifest,
            configuration.resultStream(result.input.stream.marketId),
            configuration.stream(result.input.stream.marketId),
            configuration.context(result.input.stream.marketId),
            configuration.limits.maxResultEvents,
            configuration.limits.maxSingleResultBytes,
            result,
            configuration.inputContractVersion,
        )
    }

    /** 금융·매칭 역할이 전체 결과의 수학적 관계를 확인하고 체결 이벤트 수를 반환한다. */
    fun requireResult(
        manifest: TradingClusterManifest,
        expectedStream: MatchingResultStream,
        inputStream: FundsDispatchStream,
        context: TradingMarketContext,
        maxResultEvents: Int,
        maxSingleResultBytes: Long,
        result: MatchingResultEnvelope,
        inputContractVersion: Int = 1,
    ): Int =
        validateResult(
            manifest,
            expectedStream,
            inputStream,
            context,
            maxResultEvents,
            maxSingleResultBytes,
            result,
            inputContractVersion,
            null,
        )

    private fun validateResult(
        manifest: TradingClusterManifest,
        expectedStream: MatchingResultStream,
        inputStream: FundsDispatchStream,
        context: TradingMarketContext,
        maxResultEvents: Int,
        maxSingleResultBytes: Long,
        result: MatchingResultEnvelope,
        inputContractVersion: Int,
        active: ValidatedRestingOrders?,
    ): Int {
        require(result.formatVersion == inputContractVersion)
        require(result.stream == expectedStream)
        require(result.eventCount <= maxResultEvents && result.effects.size <= maxResultEvents.toLong() + 1L)
        if (active == null) MatchingInputValidation.requireValid(manifest, context, inputStream, result.input, inputContractVersion)
        require(result.resultSequence >= result.input.dispatchSequence)
        if (inputContractVersion == 1) require(result.resultSequence == result.input.dispatchSequence)
        require(result.engineSequenceBefore in 0 until Long.MAX_VALUE && result.engineSequenceAfter >= result.engineSequenceBefore)
        require(result.canonicalBytes <= maxSingleResultBytes)
        val isExpiration = result.outcome == MatchingOutcome.EXPIRED || result.reason == MatchingNotExecutedReason.EXPIRED
        if (isExpiration) {
            val deadline = requireNotNull(result.input.order.expiresAtEpochMillis)
            require(requireNotNull(result.expiredAtEpochMillis) >= deadline && !result.input.isCancellation)
        } else {
            require(result.expiredAtEpochMillis == null)
        }
        if (result.outcome == MatchingOutcome.EXPIRED) {
            requireExpirationResult(result, context)
            return 0
        }
        if (result.input.isCancellation) {
            requireCancellationResult(manifest, context, inputStream, result, inputContractVersion)
            return 0
        }
        require(result.outcome == MatchingOutcome.MATCHED || result.outcome == MatchingOutcome.NOT_EXECUTED)
        validateEffects(manifest, context, inputStream, result, inputContractVersion, active)
        val taker = result.effects.first()
        require(taker.beforeQuantity == result.input.order.quantity)
        return when (result.outcome) {
            MatchingOutcome.NOT_EXECUTED -> {
                require(result.reason != null && result.events.isEmpty() && result.effects.size == 1)
                require(
                    result.engineSequenceAfter == result.engineSequenceBefore && taker.afterQuantity == taker.beforeQuantity &&
                        taker.disposition == MatchingOrderDisposition.NOT_EXECUTED,
                )
                0
            }

            MatchingOutcome.MATCHED -> {
                validateMatched(result, context, taker)
            }
        }
    }

    private fun validateEffects(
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

    private fun validateMatched(
        result: MatchingResultEnvelope,
        context: TradingMarketContext,
        taker: MatchingOrderEffect,
    ): Int {
        require(result.reason == null && result.eventCount > 0)
        require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, result.eventCount.toLong()))
        MatchingResultValidator.validateCompleteEvents(
            MatchingInputValidation.command(result.input),
            result.eventCount,
            Math.addExact(result.engineSequenceBefore, 1),
            result.engineSequenceAfter,
            result.events,
        )
        val lastEvent = result.events.last()
        val enteredBook = lastEvent is OrderEnteredBook
        val terminated = lastEvent as? MarketOrderTerminated
        val limitTermination = lastEvent as? LimitOrderTerminated
        val tradeCount = if (lastEvent is TradeExecuted) result.eventCount else result.eventCount - 1
        require(result.effects.size == tradeCount + 1)
        var takerRemaining = taker.beforeQuantity?.value
        var executedQuantity = 0L
        val isMarketBuy = result.input.order.orderType == OrderType.MARKET && result.input.order.side == Side.BUY
        for (index in 0 until tradeCount) {
            val trade = result.events[index] as TradeExecuted
            val maker = result.effects[index + 1]
            val makerBefore = requireNotNull(maker.beforeQuantity)
            val makerAfter = requireNotNull(maker.afterQuantity)
            require(
                maker.origin.dispatchSequence < result.input.dispatchSequence &&
                    maker.origin.admissionSequence < result.input.admissionSequence,
            )
            require(
                maker.orderId == trade.makerOrderId && maker.userId == trade.makerUserId && maker.side != result.input.order.side,
            )
            require(maker.origin.order.canRest()) {
                "a market order cannot be a resting maker"
            }
            require(trade.price == maker.origin.order.price && trade.quantity <= makerBefore)
            if (takerRemaining != null) {
                require(trade.quantity.value == minOf(takerRemaining, makerBefore.value)) {
                    "result skips visible maker quantity"
                }
            }
            context.market.requireOrderUnits(trade.price, trade.quantity)
            require(makerAfter.value == Math.subtractExact(makerBefore.value, trade.quantity.value))
            require(
                maker.disposition ==
                    if (makerAfter.isZero()) MatchingOrderDisposition.TERMINAL else MatchingOrderDisposition.RESTING,
            )
            if (index < tradeCount - 1) {
                require(makerAfter.isZero()) { "result skips visible maker quantity" }
            }
            if (isMarketBuy && !makerAfter.isZero()) {
                require(terminated != null && terminated.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
                    "market buy with remaining maker quantity must exhaust its budget"
                }
                requireMarketBuyCannotAfford(
                    result.input,
                    trade.price,
                    Quantity(context.market.quantityStep),
                    terminated.executedQuoteAmount.value,
                )
            }
            takerRemaining = takerRemaining?.let { remaining -> Math.subtractExact(remaining, trade.quantity.value) }
            executedQuantity = Math.addExact(executedQuantity, trade.quantity.value)
            if (index > 0) {
                val previous = result.effects[index]
                if (previous.origin.order.price == maker.origin.order.price) {
                    require(
                        previous.origin.marketAdmissionSequence < maker.origin.marketAdmissionSequence,
                    ) { "maker FIFO differs" }
                }
            }
        }
        require(taker.afterQuantity?.value == takerRemaining)
        if (terminated != null) {
            require(result.input.order.orderType == OrderType.MARKET && !enteredBook)
            require(taker.disposition == MatchingOrderDisposition.MARKET_TERMINATED)
            require(terminated.executedQuantity.value == executedQuantity && terminated.remainingQuantity?.value == takerRemaining)
            if (isMarketBuy && tradeCount == 0 && terminated.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
                requireMarketBuyCannotAfford(
                    result.input,
                    requireNotNull(terminated.referencePrice),
                    Quantity(context.market.quantityStep),
                    previousQuote = 0,
                )
            }
        } else if (limitTermination != null) {
            require(
                result.input.order.orderType == OrderType.LIMIT && result.input.order.timeInForce == limitTermination.timeInForce,
            )
            val disposition =
                if (limitTermination.timeInForce == TimeInForce.FOK) {
                    MatchingOrderDisposition.FOK_TERMINATED
                } else {
                    MatchingOrderDisposition.IOC_TERMINATED
                }
            require(taker.disposition == disposition)
            require(limitTermination.filledQuantity.value == executedQuantity)
            require(limitTermination.cancelledQuantity.value == takerRemaining)
        } else {
            require(result.input.order.canRest())
            val expectedDisposition =
                if (takerRemaining == 0L) {
                    MatchingOrderDisposition.TERMINAL
                } else {
                    MatchingOrderDisposition.RESTING
                }
            require(taker.disposition == expectedDisposition)
            require(enteredBook == (requireNotNull(takerRemaining) > 0))
        }
        return tradeCount
    }

    private fun requireExpirationResult(
        result: MatchingResultEnvelope,
        context: TradingMarketContext,
    ) {
        require(
            result.resultSequence > result.input.dispatchSequence && result.reason == null &&
                result.eventCount == 1 && result.effects.size == 1,
        )
        require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, 1))
        MatchingResultValidator.validateCompleteEvents(
            MatchingInputValidation.expirationCommand(result.input),
            1,
            result.engineSequenceAfter,
            result.engineSequenceAfter,
            result.events,
        )
        val event = result.events.single() as? OrderCancelled ?: throw IllegalArgumentException("missing expiration event")
        val effect = result.effects.single()
        val remaining = requireNotNull(effect.beforeQuantity)
        require(
            effect.origin == result.input && effect.disposition == MatchingOrderDisposition.EXPIRED &&
                remaining.value > 0L && remaining == event.remainingQuantity &&
                remaining <= requireNotNull(result.input.order.quantity) && effect.afterQuantity == Quantity.ZERO,
        )
        context.market.requireOrderUnits(requireNotNull(result.input.order.price), remaining)
    }

    /** 마지막 maker의 수량이 남으면 한 step을 더 살 예산이 없는지 확인한다. */
    private fun requireMarketBuyCannotAfford(
        input: FundsOrderDispatch,
        price: Price,
        quantity: Quantity,
        previousQuote: Long,
    ) {
        val market = input.context.market
        val budget = requireNotNull(input.order.quoteBudget).value
        val quoteAmount =
            try {
                market.quoteAmount(price, quantity).value
            } catch (_: IllegalArgumentException) {
                return
            }
        if (quoteAmount > budget - previousQuote) return
        val totalQuote = previousQuote + quoteAmount
        val feeRate =
            input.context.feePolicySnapshot
                .rateFor(LiquidityRole.TAKER)
                .partsPerMillion
        val totalFee = calculateMarketOrderFee(Amount(totalQuote), feeRate).value
        require(totalFee > budget - totalQuote) { "market buy leaves an affordable maker quantity" }
    }

    private fun requireCancellationResult(
        manifest: TradingClusterManifest,
        context: TradingMarketContext,
        inputStream: FundsDispatchStream,
        result: MatchingResultEnvelope,
        inputContractVersion: Int,
    ) {
        require(result.reason == null && result.eventCount == 1)
        require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, 1))
        MatchingResultValidator.validateCompleteEvents(
            MatchingInputValidation.cancelCommand(result.input),
            1,
            result.engineSequenceAfter,
            result.engineSequenceAfter,
            result.events,
        )
        when (result.outcome) {
            MatchingOutcome.CANCELLED -> {
                val event = result.events.single() as? OrderCancelled ?: throw IllegalArgumentException("missing cancellation event")
                require(result.effects.size == 1)
                val effect = result.effects.single()
                MatchingInputValidation.requireValid(manifest, context, inputStream, effect.origin, inputContractVersion)
                MatchingInputValidation.requireCancellationOrigin(result.input, effect.origin)
                val before = requireNotNull(effect.beforeQuantity)
                val after = requireNotNull(effect.afterQuantity)
                require(before == event.remainingQuantity && before.value > 0)
                require(before <= requireNotNull(effect.origin.order.quantity) && after.isZero())
                require(effect.disposition == MatchingOrderDisposition.CANCELLED)
                context.market.requireOrderUnits(requireNotNull(effect.origin.order.price), before)
            }

            MatchingOutcome.CANCEL_REJECTED -> {
                val event =
                    result.events.single() as? OrderCancelRejected ?: throw IllegalArgumentException("missing cancellation rejection")
                require(event.reason == "order not found") { "invalid cancellation rejection reason" }
                require(result.effects.isEmpty())
            }

            else -> {
                throw IllegalArgumentException("cancellation result contains submit outcome")
            }
        }
    }
}
