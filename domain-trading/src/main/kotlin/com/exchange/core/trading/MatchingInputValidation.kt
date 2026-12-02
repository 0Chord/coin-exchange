package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.LiquidityRole
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.matching.CancelOrderCommand
import com.exchange.core.matching.LimitOrderTerminated
import com.exchange.core.matching.MarketOrderTerminated
import com.exchange.core.matching.MarketOrderTerminationReason
import com.exchange.core.matching.MatchingResultState
import com.exchange.core.matching.OrderCancelRejected
import com.exchange.core.matching.OrderCancelled
import com.exchange.core.matching.OrderEnteredBook
import com.exchange.core.matching.SubmitOrderCommand
import com.exchange.core.matching.TradeExecuted
import com.exchange.core.order.BuyOrderFundingQuoteCalculator
import com.exchange.core.order.OrderReservationCalculator
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.calculateMarketOrderFee
import com.exchange.core.order.calculateQuoteAmount

/** 자금 잔고를 읽지 않고 승인 원본의 수학적 관계만 검사한다. 실제 발신자 인증은 relay의 책임이다. */
internal object MatchingInputValidation {
    val reservationCalculator: OrderReservationCalculator =
        OrderReservationCalculator(BuyOrderFundingQuoteCalculator(TradingFeeReserveCalculator()))

    fun requireValid(
        configuration: MatchingIntakeConfiguration,
        input: FundsOrderDispatch,
    ) {
        require(configuration.matches(input.stream)) { "matching input stream differs" }
        requireValid(
            configuration.manifest,
            configuration.context(input.stream.marketId),
            input.stream,
            input,
            configuration.inputContractVersion,
        )
    }

    fun requireValid(
        manifest: TradingClusterManifest,
        context: TradingMarketContext,
        expectedStream: FundsDispatchStream,
        input: FundsOrderDispatch,
        inputContractVersion: Int = 1,
    ) {
        require(inputContractVersion in 1..2 && input.formatVersion == inputContractVersion && input.stream == expectedStream) {
            "matching input stream differs"
        }
        require(
            input.dispatchSequence > 0 && input.admissionSequence > 0 &&
                input.marketAdmissionSequence in 1..input.dispatchSequence && input.marketAdmissionSequence <= input.admissionSequence,
        )
        if (inputContractVersion == 1) {
            require(!input.isCancellation && input.admissionSequence >= input.dispatchSequence)
            require(input.marketAdmissionSequence == input.dispatchSequence)
        }
        val order = input.order
        require(input.context == context && order.marketId == input.stream.marketId)
        require(TradingIdentifiers.matchesOrder(order.orderId, manifest.lineage, input.admissionSequence)) {
            "matching approval identity differs"
        }
        val maxIdentifierBytes = manifest.limits.maxIdentifierBytes
        require(
            tradingTextBytes(order.marketId.value) <= maxIdentifierBytes &&
                tradingTextBytes(order.orderId.value) <= maxIdentifierBytes &&
                tradingTextBytes(order.userId.value) <= maxIdentifierBytes,
        ) { "matching identifier exceeds limit" }
        require(':' !in order.userId.value) { "matching user identifier differs from admission contract" }
        input.cancel?.let { cancel ->
            require(cancel.requestToken.userId == order.userId) { "matching cancellation requester differs" }
            require(inputContractVersion == 2 && cancel.cancelSequence > 0)
            require(cancel.cancelId == TradingIdentifiers.cancel(manifest.lineage, cancel.cancelSequence)) {
                "matching cancellation identity differs"
            }
            require(cancel.targetInputSequence in input.marketAdmissionSequence until input.dispatchSequence) {
                "matching cancellation must follow its target input"
            }
        }
        val deadline = order.expiresAtEpochMillis
        if (order.timeInForce == TimeInForce.GTD) {
            require(inputContractVersion == 2 && order.orderType == OrderType.LIMIT && deadline != null && deadline > 0L)
        } else {
            require(deadline == null)
        }
        when (order.orderType) {
            OrderType.LIMIT -> {
                require(order.timeInForce == TimeInForce.GTC || inputContractVersion == 2)
            }

            OrderType.MARKET -> {
                require(order.timeInForce == TimeInForce.IOC)
            }
        }
        val requirement =
            reservationCalculator.calculate(
                context.market,
                order.side,
                order.price,
                order.quantity,
                context.feePolicySnapshot,
                order.orderType,
                order.quoteBudget,
            )
        require(
            input.reservation.matchesInitial(
                marketId = order.marketId,
                orderId = order.orderId,
                userId = order.userId,
                side = order.side,
                limitPrice = order.price,
                quantity = order.quantity,
                requirement = requirement,
                feePolicySnapshot = context.feePolicySnapshot,
                orderType = order.orderType,
                quoteBudget = order.quoteBudget,
            ),
        ) { "matching initial reservation differs" }
    }

    fun command(input: FundsOrderDispatch): SubmitOrderCommand {
        require(!input.isCancellation) { "cancellation is not a submit command" }
        val order = input.order
        val isMarket = order.orderType == OrderType.MARKET
        val takerFeeRate =
            if (isMarket) {
                input.context.feePolicySnapshot
                    .rateFor(LiquidityRole.TAKER)
                    .partsPerMillion
            } else {
                null
            }
        return SubmitOrderCommand(
            marketId = order.marketId,
            orderId = order.orderId,
            userId = order.userId,
            side = order.side,
            orderType = order.orderType,
            timeInForce = if (order.timeInForce == TimeInForce.GTD) TimeInForce.GTC else order.timeInForce,
            price = order.price,
            quantity = order.quantity,
            quoteBudget = order.quoteBudget,
            marketDefinition = if (isMarket) input.context.market else null,
            takerFeePartsPerMillion = takerFeeRate,
        )
    }

    fun cancelCommand(input: FundsOrderDispatch): CancelOrderCommand {
        require(input.isCancellation)
        return CancelOrderCommand(input.order.marketId, input.order.orderId, requireNotNull(input.cancel).requestToken.userId)
    }

    fun expirationCommand(input: FundsOrderDispatch): CancelOrderCommand {
        require(!input.isCancellation && input.order.timeInForce == TimeInForce.GTD)
        return CancelOrderCommand(input.order.marketId, input.order.orderId, input.order.userId)
    }

    fun requireCancellationOrigin(
        input: FundsOrderDispatch,
        origin: FundsOrderDispatch,
    ) {
        require(input.isCancellation && !origin.isCancellation && origin.dispatchSequence < input.dispatchSequence)
        require(requireNotNull(input.cancel).targetInputSequence == origin.dispatchSequence)
        require(input.inputContractVersion == origin.inputContractVersion)
        require(
            input.stream == origin.stream && input.admissionSequence == origin.admissionSequence &&
                input.marketAdmissionSequence == origin.marketAdmissionSequence && input.order == origin.order &&
                input.reservation == origin.reservation && input.context == origin.context,
        ) { "matching cancellation target origin differs" }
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
    ): Int {
        require(result.formatVersion == inputContractVersion)
        require(result.stream == expectedStream)
        require(result.eventCount <= maxResultEvents && result.effects.size <= maxResultEvents.toLong() + 1L)
        requireValid(manifest, context, inputStream, result.input, inputContractVersion)
        require(result.resultSequence >= result.input.dispatchSequence)
        if (inputContractVersion == 1) require(result.resultSequence == result.input.dispatchSequence)
        require(result.engineSequenceBefore in 0 until Long.MAX_VALUE && result.engineSequenceAfter >= result.engineSequenceBefore)
        require(
            result.eventCount <= maxResultEvents && result.canonicalBytes <= maxSingleResultBytes,
        )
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
        require(result.effects.isNotEmpty() && result.effects.first().origin == result.input) { "result taker effect differs" }
        val effects = result.effects
        if (effects.size == 2) {
            require(effects[0].orderId != effects[1].orderId) { "duplicate result effect" }
        } else if (effects.size > 2) {
            require(effects.mapTo(HashSet(effects.size)) { it.orderId }.size == effects.size) { "duplicate result effect" }
        }
        for (effect in effects) {
            require(!effect.origin.isCancellation) { "submit effect must contain an admission origin" }
            if (effect.origin != result.input) requireValid(manifest, context, inputStream, effect.origin, inputContractVersion)
            require(effect.origin.stream == result.input.stream)
            val before = effect.beforeQuantity
            val after = effect.afterQuantity
            if (effect.origin.order.quantity == null) {
                require(before == null && after == null && effect.origin.order.side == Side.BUY)
            } else {
                require(before != null && after != null && before.value > 0 && before <= requireNotNull(effect.origin.order.quantity))
                require(after <= before)
                context.market.requireQuantityUnits(before)
                context.market.requireQuantityUnits(after)
            }
        }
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
                require(result.reason == null && result.eventCount > 0)
                require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, result.eventCount.toLong()))
                MatchingResultState.validateCompleteEvents(
                    command(result.input),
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
                var executedQuote = 0L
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
                    require(isRestingLimit(maker.origin.order)) {
                        "a market order cannot be a resting maker"
                    }
                    require(trade.price == maker.origin.order.price && trade.quantity <= makerBefore)
                    // 보이는 maker의 잔량을 두고 다음 maker로 건너뛰는 결과는 정상 매칭이 만들 수 없다.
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
                        require(terminated?.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
                            "market buy with remaining maker quantity must exhaust its budget"
                        }
                        val oneMoreStep = Quantity(Math.addExact(trade.quantity.value, context.market.quantityStep))
                        requireMarketBuyCannotAfford(result.input, trade.price, oneMoreStep, executedQuote)
                    }
                    if (isMarketBuy) {
                        executedQuote =
                            Math.addExact(
                                executedQuote,
                                calculateQuoteAmount(trade.price, trade.quantity, context.market.baseAssetScale).value,
                            )
                    }
                    takerRemaining = takerRemaining?.let { remaining -> Math.subtractExact(remaining, trade.quantity.value) }
                    executedQuantity = Math.addExact(executedQuantity, trade.quantity.value)
                    if (index > 0) {
                        val previous = result.effects[index]
                        if (previous.origin.order.price ==
                            maker.origin.order.price
                        ) {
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
                    require(isRestingLimit(result.input.order))
                    val expectedDisposition =
                        if (takerRemaining ==
                            0L
                        ) {
                            MatchingOrderDisposition.TERMINAL
                        } else {
                            MatchingOrderDisposition.RESTING
                        }
                    require(taker.disposition == expectedDisposition)
                    require(enteredBook == (requireNotNull(takerRemaining) > 0))
                }
                tradeCount
            }
        }
    }

    private fun isRestingLimit(order: OrderAdmissionInput): Boolean =
        order.orderType == OrderType.LIMIT && (order.timeInForce == TimeInForce.GTC || order.timeInForce == TimeInForce.GTD)

    private fun requireExpirationResult(
        result: MatchingResultEnvelope,
        context: TradingMarketContext,
    ) {
        require(
            result.resultSequence > result.input.dispatchSequence && result.reason == null &&
                result.eventCount == 1 && result.effects.size == 1,
        )
        require(result.engineSequenceAfter == Math.addExact(result.engineSequenceBefore, 1))
        MatchingResultState.validateCompleteEvents(
            expirationCommand(result.input),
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
                calculateQuoteAmount(price, quantity, market.baseAssetScale).value
            } catch (_: IllegalArgumentException) {
                // 검증된 tick/step이므로 Long 범위를 넘는 대금은 예산에 들어갈 수 없다.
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
        MatchingResultState.validateCompleteEvents(
            cancelCommand(result.input),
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
                requireValid(manifest, context, inputStream, effect.origin, inputContractVersion)
                requireCancellationOrigin(result.input, effect.origin)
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
