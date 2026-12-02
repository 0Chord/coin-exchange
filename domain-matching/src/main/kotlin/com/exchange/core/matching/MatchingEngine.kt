package com.exchange.core.matching

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.calculateMarketOrderFee
import com.exchange.core.order.calculateQuoteAmount
import java.util.Collections

/**
 * 매칭 상태의 소유자. 한 실행자가 같은 마켓의 명령을 순차 호출해야 한다.
 *
 * 새 주문은 [prepareSubmit]으로 읽기 전용 후보를 만들고 [apply]에서만 반영한다.
 * 취소도 [prepareCancel]로 후보를 만든 뒤 [apply]에서만 주문장과 순번을 변경한다.
 */
class MatchingEngine {
    private val orderBooks = HashMap<MarketId, OrderBook>()
    private val lastEngineSequences = HashMap<MarketId, Long>()
    private val seenOrderIds = HashMap<MarketId, MutableSet<OrderId>>()

    // 로컬 계획의 발급자 확인에만 쓰며 거래 ID·복제 결과에는 넣지 않는다.
    private var planToken = Any()
    private var checkpointRestored = false

    /** 영속 이력으로 중복을 정확히 검출하는 공통 소유자만 이 활성 상태를 복원할 수 있다. */
    fun activeCheckpoint(): MatchingCheckpoint =
        MatchingCheckpoint(
            lastEngineSequences.keys.sortedBy { it.value }.map { marketId ->
                MatchingCheckpoint.Market(
                    marketId,
                    lastEngineSequence(marketId),
                    restingOrders(marketId).map {
                        MatchingCheckpoint.Order(it.orderId, it.userId, it.side, it.price, it.originalQuantity, it.remainingQuantity)
                    },
                )
            },
        )

    /** 주문 실행이나 매칭 이벤트 발행 없이 빈 엔진을 재구성한다. */
    fun restoreActiveCheckpoint(checkpoint: MatchingCheckpoint) {
        check(!checkpointRestored && orderBooks.isEmpty() && lastEngineSequences.isEmpty() && seenOrderIds.isEmpty()) {
            "matching checkpoint requires an empty engine"
        }
        val restoredBooks = HashMap<MarketId, OrderBook>()
        val restoredSequences = HashMap<MarketId, Long>()
        val restoredIdentities = HashMap<MarketId, MutableSet<OrderId>>()
        for (market in checkpoint.markets) {
            require(market.lastEngineSequence > 0) { "checkpoint market sequence must be positive" }
            require(restoredSequences.put(market.marketId, market.lastEngineSequence) == null) { "duplicate checkpoint market" }
            val book = OrderBook()
            val identities = hashSetOf<OrderId>()
            var previous: MatchingCheckpoint.Order? = null
            for (order in market.orders) {
                require(identities.add(order.orderId)) { "duplicate checkpoint resting order" }
                previous?.let {
                    require(it.side != Side.SELL || order.side == Side.SELL) { "checkpoint bids must precede asks" }
                    if (it.side == order.side) {
                        require(if (order.side == Side.BUY) it.price >= order.price else it.price <= order.price) {
                            "checkpoint price priority is invalid"
                        }
                    }
                }
                book.addRestingOrder(
                    BookOrder(order.orderId, order.userId, order.side, order.price, order.originalQuantity, order.remainingQuantity),
                )
                previous = order
            }
            val bid = book.bestBid()
            val ask = book.bestAsk()
            require(bid == null || ask == null || bid < ask) { "checkpoint contains crossed books" }
            restoredBooks[market.marketId] = book
            if (identities.isNotEmpty()) restoredIdentities[market.marketId] = identities
        }
        orderBooks.putAll(restoredBooks)
        lastEngineSequences.putAll(restoredSequences)
        seenOrderIds.putAll(restoredIdentities)
        // 빈 체크포인트여도 복원 이전에 준비한 후보는 무효화한다.
        planToken = Any()
        checkpointRestored = true
    }

    fun process(command: MatchingCommand): List<MatchingEvent> =
        when (command) {
            is SubmitOrderCommand -> apply(prepareSubmit(command))
            is CancelOrderCommand -> apply(prepareCancel(command))
        }

    /** 매수 가격 우선·매도 가격 우선, 같은 가격 FIFO 순서의 현재 주문 값 복사본. */
    fun restingOrders(
        marketId: MarketId,
        offset: Int = 0,
        limit: Int = Int.MAX_VALUE,
    ): List<RestingOrderSnapshot> {
        require(offset >= 0 && limit >= 0)
        val book = orderBooks[marketId]
        val orders =
            if (book == null) {
                emptyList()
            } else {
                (book.oppositeOrders(Side.SELL) + book.oppositeOrders(Side.BUY))
                    .drop(offset)
                    .take(limit)
                    .map { order ->
                        RestingOrderSnapshot(
                            order.orderId,
                            order.userId,
                            order.side,
                            order.price,
                            order.originalQuantity,
                            order.remainingQuantity,
                        )
                    }.toList()
            }
        return Collections.unmodifiableList(orders)
    }

    /**
     * 영속 이력에서 정확한 중복 검출을 유지하는 소유자에 한해서만 종료 식별자를 해제한다.
     * 엔진을 독립적으로 호출하면 기존과 같이 엔진 수명 동안 식별자 중복을 막는다.
     */
    fun releaseTerminalOrderIdentity(
        marketId: MarketId,
        orderId: OrderId,
    ) {
        check(orderBooks[marketId]?.find(orderId) == null) { "cannot release a resting order identity" }
        seenOrderIds[marketId]?.let { seen ->
            seen.remove(orderId)
            if (seen.isEmpty()) seenOrderIds.remove(marketId)
        }
    }

    /** 조회만으로 없는 마켓의 주문장이나 순번을 만들지 않는다. */
    fun lastEngineSequence(marketId: MarketId): Long = lastSequence(marketId)

    /** 완결 결과가 한도보다 크면 일부 후보도 발급하지 않는다. */
    fun prepareSubmitBounded(
        command: SubmitOrderCommand,
        maxEvents: Int,
    ): BoundedSubmitPreparation {
        require(maxEvents > 0) { "maxEvents must be positive" }
        return prepare(command, maxEvents)
    }

    /** 가격·FIFO 순으로 읽기만 한다. 후보를 버려도 별도 해제 작업이 필요 없다. */
    fun prepareSubmit(command: SubmitOrderCommand): SubmitOrderPlan =
        when (val prepared = prepare(command, Int.MAX_VALUE)) {
            is BoundedSubmitPreparation.Prepared -> prepared.plan
            BoundedSubmitPreparation.SequenceExhausted -> throw ArithmeticException("long overflow")
            BoundedSubmitPreparation.TooLarge -> throw IllegalArgumentException("matching result exceeds maximum event count")
        }

    private fun prepare(
        command: SubmitOrderCommand,
        maxEvents: Int,
    ): BoundedSubmitPreparation {
        validateSupportedSubmit(command)
        validateNewOrderId(command)
        val baseSequence = lastSequence(command.marketId)
        if (baseSequence == Long.MAX_VALUE) return BoundedSubmitPreparation.SequenceExhausted
        if (command.orderType == OrderType.MARKET) return prepareMarket(command, maxEvents)
        val fills = mutableListOf<MakerFill>()
        val events = mutableListOf<MatchingEvent>()
        val limitPrice = requireNotNull(command.price)
        val initialQuantity = requireNotNull(command.quantity)
        val fillOrKill = command.timeInForce == TimeInForce.FOK
        var remaining = initialQuantity
        var fillLimitFailure: BoundedSubmitPreparation? = null

        // 다음 사건의 값 객체를 만들기 전에 검사해 임시 목록도 고정 한도를 넘지 않는다.
        fun cannotAppend(): BoundedSubmitPreparation? =
            when {
                baseSequence > Long.MAX_VALUE - (events.size.toLong() + 1) -> BoundedSubmitPreparation.SequenceExhausted
                events.size == maxEvents -> BoundedSubmitPreparation.TooLarge
                else -> null
            }

        // 없는 마켓을 읽을 때 getOrPut으로 빈 주문장을 만들지 않는다.
        val makers = orderBooks[command.marketId]?.oppositeOrders(command.side) ?: emptySequence()
        for (maker in makers) {
            if (!priceCrosses(command.side, limitPrice, maker.price)) break
            val quantity = minOf(remaining, maker.remainingQuantity)
            remaining -= quantity
            val failure = fillLimitFailure ?: cannotAppend()
            if (failure != null) {
                if (!fillOrKill || remaining.isZero()) return failure
                // 전량 가능 여부를 끝까지 보되 이벤트 한도를 넘은 후보는 만들지 않는다.
                fillLimitFailure = failure
                continue
            }
            fills +=
                MakerFill(
                    maker.orderId,
                    maker.userId,
                    maker.side,
                    maker.price,
                    maker.originalQuantity,
                    maker.remainingQuantity,
                    quantity,
                )
            events +=
                TradeExecuted(
                    command.marketId,
                    sequenceAt(baseSequence, events.size),
                    maker.orderId,
                    command.orderId,
                    maker.userId,
                    command.userId,
                    command.side,
                    maker.price,
                    quantity,
                )
            if (remaining.isZero()) break
        }
        if (fillOrKill && !remaining.isZero()) {
            // 수량 부족의 결과에는 체결 후보를 포함하지 않으므로 종료 한 건만 필요하다.
            fills.clear()
            events.clear()
            remaining = initialQuantity
        }
        val immediate = command.timeInForce != TimeInForce.GTC
        if (immediate) {
            cannotAppend()?.let { return it }
            val engineSequence = sequenceAt(baseSequence, events.size)
            val filled = initialQuantity - remaining
            val termination =
                if (fillOrKill) {
                    LimitFokTerminated(command.marketId, engineSequence, command.orderId, filled, remaining)
                } else {
                    LimitIocTerminated(command.marketId, engineSequence, command.orderId, filled, remaining)
                }
            events += termination
        } else if (!remaining.isZero()) {
            cannotAppend()?.let { return it }
            events +=
                OrderEnteredBook(
                    command.marketId,
                    sequenceAt(baseSequence, events.size),
                    command.orderId,
                    command.userId,
                    command.side,
                    limitPrice,
                    remaining,
                )
        }
        val restingQuantity = if (immediate) Quantity.ZERO else remaining
        return BoundedSubmitPreparation.Prepared(SubmitOrderPlan(planToken, baseSequence, command, fills, restingQuantity, events))
    }

    private fun prepareMarket(
        command: SubmitOrderCommand,
        maxEvents: Int,
    ): BoundedSubmitPreparation {
        val market = requireNotNull(command.marketDefinition)
        val feeRate = requireNotNull(command.takerFeePartsPerMillion)
        val baseSequence = lastSequence(command.marketId)
        val fills = mutableListOf<MakerFill>()
        val events = mutableListOf<MatchingEvent>()
        var remainingQuantity = command.quantity
        var executedQuantity = 0L
        var executedQuote = 0L
        var actualFee = 0L
        var referencePrice: Price? = null
        val makers = (orderBooks[command.marketId]?.oppositeOrders(command.side) ?: emptySequence()).iterator()

        fun appendFailure(): BoundedSubmitPreparation? =
            when {
                baseSequence > Long.MAX_VALUE - (events.size.toLong() + 1) -> BoundedSubmitPreparation.SequenceExhausted
                events.size == maxEvents -> BoundedSubmitPreparation.TooLarge
                else -> null
            }

        val reason: MarketOrderTerminationReason
        while (true) {
            if (remainingQuantity?.isZero() == true) {
                reason = MarketOrderTerminationReason.QUANTITY_FILLED
                break
            }
            val remainingBudget = command.quoteBudget?.let { budget -> budget.value - executedQuote - actualFee }
            if (remainingBudget == 0L) {
                reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED
                break
            }
            if (!makers.hasNext()) {
                reason = MarketOrderTerminationReason.NO_LIQUIDITY
                break
            }
            val maker = makers.next()
            market.requireOrderUnits(maker.price, maker.remainingQuantity)
            if (referencePrice == null) referencePrice = maker.price
            if (!marketPriceProtected(command, referencePrice, maker.price)) {
                reason = MarketOrderTerminationReason.PRICE_PROTECTION
                break
            }
            val quantity =
                if (command.side == Side.BUY) {
                    affordableMarketQuantity(command, maker.price, maker.remainingQuantity, executedQuote)
                } else {
                    minOf(requireNotNull(remainingQuantity), maker.remainingQuantity)
                }
            if (quantity.isZero()) {
                reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED
                break
            }
            val failure = appendFailure()
            if (failure != null) return failure
            val quoteAmount = calculateQuoteAmount(maker.price, quantity, market.baseAssetScale)
            executedQuote = Math.addExact(executedQuote, quoteAmount.value)
            executedQuantity = Math.addExact(executedQuantity, quantity.value)
            actualFee = calculateMarketOrderFee(Amount(executedQuote), feeRate).value
            fills +=
                MakerFill(
                    orderId = maker.orderId,
                    userId = maker.userId,
                    side = maker.side,
                    price = maker.price,
                    originalQuantity = maker.originalQuantity,
                    remainingQuantity = maker.remainingQuantity,
                    filledQuantity = quantity,
                )
            events +=
                TradeExecuted(
                    marketId = command.marketId,
                    engineSequence = sequenceAt(baseSequence, events.size),
                    makerOrderId = maker.orderId,
                    takerOrderId = command.orderId,
                    makerUserId = maker.userId,
                    takerUserId = command.userId,
                    side = command.side,
                    price = maker.price,
                    quantity = quantity,
                )
            remainingQuantity = remainingQuantity?.minus(quantity)
            if (quantity < maker.remainingQuantity && command.side == Side.BUY) {
                reason = MarketOrderTerminationReason.BUDGET_EXHAUSTED
                break
            }
        }
        val failure = appendFailure()
        if (failure != null) return failure
        events +=
            MarketOrderTerminated(
                marketId = command.marketId,
                engineSequence = sequenceAt(baseSequence, events.size),
                orderId = command.orderId,
                userId = command.userId,
                side = command.side,
                reason = reason,
                executedQuantity = Quantity(executedQuantity),
                executedQuoteAmount = Amount(executedQuote),
                actualFee = Amount(actualFee),
                remainingQuantity = remainingQuantity,
                unusedQuoteBudget = command.quoteBudget?.let { budget -> Amount(budget.value - executedQuote - actualFee) },
                referencePrice = referencePrice,
            )
        return BoundedSubmitPreparation.Prepared(
            SubmitOrderPlan(planToken, baseSequence, command, fills, Quantity.ZERO, events),
        )
    }

    /** 후보 생성이 아닌 같은 마켓의 실제 처리가 기준 상태를 전진시킨다. */
    fun validate(plan: SubmitOrderPlan) {
        require(plan.belongsTo(planToken)) { "matching plan belongs to another engine" }
        val command = plan.command
        check(lastSequence(command.marketId) == plan.baseSequence) { "matching plan is stale or already applied" }
        validateSupportedSubmit(command)
        validateNewOrderId(command)
        check(plan.events.isNotEmpty()) { "matching plan must contain an event" }
        check(plan.lastEngineSequence == Math.addExact(plan.baseSequence, plan.events.size.toLong())) { "invalid plan sequence range" }

        if (command.orderType == OrderType.MARKET) {
            validateMarketPlan(plan)
            return
        }
        val limitPrice = requireNotNull(command.price)
        val initialQuantity = requireNotNull(command.quantity)
        val immediate = command.timeInForce != TimeInForce.GTC
        val fillOrKill = command.timeInForce == TimeInForce.FOK
        val hasResting = !plan.restingQuantity.isZero()
        val hasEndEvent = immediate || hasResting
        check(plan.events.size == plan.fills.size + if (hasEndEvent) 1 else 0) { "invalid matching plan event count" }
        val book = orderBooks[command.marketId]
        val makerCursor = (book?.oppositeOrders(command.side) ?: emptySequence()).iterator()
        var filled = 0L
        val makers = if (plan.fills.size > 1) hashSetOf<OrderId>() else null
        plan.fills.forEachIndexed { index, fill ->
            check(makerCursor.hasNext()) { "matching plan maker is missing" }
            val maker = makerCursor.next()
            check(fill.matches(maker)) { "matching plan maker or price/FIFO position changed" }
            check(book?.find(fill.orderId) === maker) { "matching plan maker index changed" }
            check((makers == null || makers.add(fill.orderId)) && fill.orderId != command.orderId) { "invalid matching plan maker" }
            check(
                fill.side != command.side && priceCrosses(command.side, limitPrice, fill.price),
            ) { "invalid matching plan price or side" }
            val available = minOf(initialQuantity.value - filled, maker.remainingQuantity.value)
            check(available > 0 && fill.filledQuantity.value == available) { "invalid matching plan fill quantity" }
            filled += available
            val event = plan.events[index]
            check(
                event is TradeExecuted && event.marketId == command.marketId &&
                    event.engineSequence == sequenceAt(plan.baseSequence, index) &&
                    event.makerOrderId == fill.orderId && event.takerOrderId == command.orderId &&
                    event.makerUserId == fill.userId && event.takerUserId == command.userId &&
                    event.side == command.side && event.price == fill.price && event.quantity == fill.filledQuantity,
            ) { "matching plan event does not match maker change" }
        }
        val remaining = Quantity(initialQuantity.value - filled)
        if (fillOrKill) {
            if (filled == 0L) {
                // 종료만 하는 계획은 maker 체결 내역이 없으므로 현재 호가로 전량 불가를 대조한다.
                var uncovered = remaining.value
                for (maker in makerCursor) {
                    if (!priceCrosses(command.side, limitPrice, maker.price)) break
                    check(book?.find(maker.orderId) === maker) { "matching plan maker index changed" }
                    uncovered -= minOf(uncovered, maker.remainingQuantity.value)
                    check(uncovered > 0) { "FOK matching plan discards a full fill" }
                }
            } else {
                check(remaining.isZero()) { "FOK matching plan has a partial fill" }
            }
        } else if (!remaining.isZero() && makerCursor.hasNext()) {
            check(!priceCrosses(command.side, limitPrice, makerCursor.next().price)) { "matching plan leaves a matchable maker" }
        }
        if (immediate) {
            val ended = plan.events.last()
            check(
                !hasResting && ended is LimitOrderTerminated && ended.timeInForce == command.timeInForce &&
                    ended.marketId == command.marketId && ended.engineSequence == plan.lastEngineSequence &&
                    ended.orderId == command.orderId && ended.filledQuantity.value == filled && ended.cancelledQuantity == remaining,
            ) { "invalid limit order matching termination" }
            return
        }
        check(plan.restingQuantity == remaining) { "matching plan quantity is not conserved" }
        if (hasResting) {
            val event = plan.events.last()
            check(
                event is OrderEnteredBook && event.marketId == command.marketId &&
                    event.engineSequence == sequenceAt(plan.baseSequence, plan.fills.size) &&
                    event.orderId == command.orderId && event.userId == command.userId &&
                    event.side == command.side && event.price == command.price && event.remainingQuantity == plan.restingQuantity,
            ) { "matching plan resting event does not match remaining quantity" }
        }
    }

    /** 준비한 체결·합계는 직접 대조하고, 마지막 경계에서만 추가 체결 가능성을 확인한다. */
    private fun validateMarketPlan(plan: SubmitOrderPlan) {
        val command = plan.command
        check(plan.restingQuantity.isZero() && plan.events.size == plan.fills.size + 1) { "invalid market matching event count" }
        MatchingResultState.validateCompleteEvents(
            command,
            plan.events.size,
            plan.firstEngineSequence,
            plan.lastEngineSequence,
            plan.events,
        )
        val ended = plan.events.last() as MarketOrderTerminated
        val book = orderBooks[command.marketId]
        val makerCursor = (book?.oppositeOrders(command.side) ?: emptySequence()).iterator()
        val makers = if (plan.fills.size > 1) hashSetOf<OrderId>() else null
        var filledQuantity = 0L
        var referencePrice: Price? = null
        var partialMaker: BookOrder? = null
        for ((index, fill) in plan.fills.withIndex()) {
            check(makerCursor.hasNext()) { "matching plan maker is missing" }
            val maker = makerCursor.next()
            check(fill.matches(maker)) { "matching plan maker or price/FIFO position changed" }
            check(book?.find(fill.orderId) === maker) { "matching plan maker index changed" }
            check((makers == null || makers.add(fill.orderId)) && fill.orderId != command.orderId) { "invalid matching plan maker" }
            check(fill.side != command.side && fill.filledQuantity.value > 0 && fill.filledQuantity <= fill.remainingQuantity) {
                "invalid market matching fill"
            }
            if (command.side == Side.SELL) {
                val remaining = requireNotNull(command.quantity).value - filledQuantity
                check(fill.filledQuantity.value == minOf(remaining, fill.remainingQuantity.value)) { "invalid market sell quantity" }
            }
            if (fill.filledQuantity < fill.remainingQuantity) {
                check(index == plan.fills.lastIndex) { "matching plan skips a partially filled maker" }
                partialMaker = maker
            }
            if (referencePrice == null) referencePrice = maker.price
            filledQuantity = Math.addExact(filledQuantity, fill.filledQuantity.value)
            val event = plan.events[index] as TradeExecuted
            check(
                event.makerOrderId == fill.orderId && event.makerUserId == fill.userId &&
                    event.price == fill.price && event.quantity == fill.filledQuantity,
            ) { "matching plan event does not match maker change" }
        }
        if (ended.remainingQuantity?.isZero() == true) return
        if (ended.unusedQuoteBudget?.isZero() == true) {
            check(ended.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) { "invalid exhausted market budget reason" }
            return
        }

        // 부분 매수의 다음 한 단위는 다음 주문이 아니라 같은 maker에 남아 있다.
        val boundaryMaker = partialMaker ?: if (makerCursor.hasNext()) makerCursor.next() else null
        if (boundaryMaker == null) {
            check(ended.reason == MarketOrderTerminationReason.NO_LIQUIDITY && ended.referencePrice == referencePrice) {
                "market matching liquidity boundary changed"
            }
            return
        }
        val market = requireNotNull(command.marketDefinition)
        market.requireOrderUnits(boundaryMaker.price, boundaryMaker.remainingQuantity)
        if (referencePrice == null) referencePrice = boundaryMaker.price
        check(ended.referencePrice == referencePrice) { "market matching reference price changed" }
        if (!marketPriceProtected(command, referencePrice, boundaryMaker.price)) {
            check(ended.reason == MarketOrderTerminationReason.PRICE_PROTECTION) { "market matching protection boundary changed" }
            return
        }
        check(command.side == Side.BUY && ended.reason == MarketOrderTerminationReason.BUDGET_EXHAUSTED) {
            "market matching plan leaves an executable maker"
        }
        // 최대 수량을 다시 탐색하지 않는다. 한 step도 추가할 수 없으면 준비한 수량이 최대다.
        val nextQuote =
            try {
                calculateQuoteAmount(boundaryMaker.price, Quantity(market.quantityStep), market.baseAssetScale).value
            } catch (_: IllegalArgumentException) {
                return // 한 step의 대금부터 Long 범위를 넘으면 현재 예산으로 살 수 없다.
            }
        val budget = requireNotNull(command.quoteBudget).value
        val executedQuote = ended.executedQuoteAmount.value
        if (nextQuote > budget - executedQuote) return
        val candidateQuote = executedQuote + nextQuote
        val candidateFee = calculateMarketOrderFee(Amount(candidateQuote), requireNotNull(command.takerFeePartsPerMillion)).value
        check(candidateFee > budget - candidateQuote) { "market matching plan leaves an affordable quantity step" }
    }

    /** 전체 검증 뒤에만 쓴다. 예상 밖 JVM 오류의 SQL식 원상복구를 제공하지 않는다. */
    fun apply(plan: SubmitOrderPlan): List<MatchingEvent> {
        validate(plan)
        val command = plan.command
        val restingOrder =
            if (plan.restingQuantity.isZero()) {
                null
            } else {
                BookOrder(
                    command.orderId,
                    command.userId,
                    command.side,
                    requireNotNull(command.price),
                    requireNotNull(command.quantity),
                    plan.restingQuantity,
                )
            }
        val book = orderBook(command.marketId)
        seenOrderIds.getOrPut(command.marketId) { HashSet() }.add(command.orderId)
        for (fill in plan.fills) {
            val maker = checkNotNull(book.find(fill.orderId))
            maker.fill(fill.filledQuantity)
            if (maker.isFilled()) book.removeFilledOrder(maker)
        }
        if (restingOrder != null) book.addRestingOrder(restingOrder)
        lastEngineSequences[command.marketId] = plan.lastEngineSequence
        return plan.events
    }

    fun prepareCancel(command: CancelOrderCommand): CancelOrderPlan {
        // 순번이 부족하면 빈 book 생성이나 주문 삭제보다 먼저 실패한다.
        val before = lastSequence(command.marketId)
        val sequence = Math.addExact(before, 1L)
        val existing = orderBooks[command.marketId]?.find(command.orderId)
        val event =
            when {
                existing == null -> {
                    OrderCancelRejected(command.marketId, sequence, command.orderId, command.userId, "order not found")
                }

                existing.userId != command.userId -> {
                    OrderCancelRejected(command.marketId, sequence, command.orderId, command.userId, "order owner mismatch")
                }

                else -> {
                    OrderCancelled(command.marketId, sequence, existing.orderId, existing.userId, existing.remainingQuantity)
                }
            }
        return CancelOrderPlan(planToken, before, command, event)
    }

    /** 준비 뒤 같은 마켓이 전진했거나 다른 엔진에서 발급한 후보는 적용하지 않는다. */
    fun validate(plan: CancelOrderPlan) {
        require(plan.belongsTo(planToken)) { "matching plan belongs to another engine" }
        check(lastSequence(plan.command.marketId) == plan.baseSequence) { "matching plan is stale or already applied" }
    }

    fun apply(plan: CancelOrderPlan): List<MatchingEvent> {
        validate(plan)
        if (plan.event is OrderCancelled) {
            checkNotNull(orderBooks[plan.command.marketId]?.cancel(plan.command.orderId)) { "order disappeared while cancelling" }
        }
        lastEngineSequences[plan.command.marketId] = plan.lastEngineSequence
        return plan.events
    }

    private fun validateSupportedSubmit(command: SubmitOrderCommand) {
        if (command.orderType == OrderType.MARKET) {
            validateMarketCommand(command)
            return
        }
        require(command.price != null && command.quantity != null) { "LIMIT requires price and quantity" }
        require(command.quoteBudget == null) { "LIMIT cannot carry a market budget" }
    }

    private fun validateNewOrderId(command: SubmitOrderCommand) {
        require(command.orderId !in seenOrderIds.getOrDefault(command.marketId, emptySet())) { "order already exists" }
    }

    private fun priceCrosses(
        side: Side,
        limit: Price,
        maker: Price,
    ): Boolean =
        when (side) {
            Side.BUY -> maker <= limit
            Side.SELL -> maker >= limit
        }

    private fun orderBook(marketId: MarketId): OrderBook = orderBooks.getOrPut(marketId) { OrderBook() }

    private fun lastSequence(marketId: MarketId): Long = lastEngineSequences[marketId] ?: 0L

    private fun sequenceAt(
        last: Long,
        eventIndex: Int,
    ): Long = Math.addExact(last, eventIndex.toLong() + 1)
}
