package com.exchange.core.matching.engine

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.matching.book.BookOrder
import com.exchange.core.matching.book.OrderBook
import com.exchange.core.matching.command.CancelOrderCommand
import com.exchange.core.matching.command.MatchingCommand
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.command.ValidatedLimitOrder
import com.exchange.core.matching.command.ValidatedMarketOrder
import com.exchange.core.matching.event.MatchingEvent
import com.exchange.core.matching.event.OrderCancelRejected
import com.exchange.core.matching.event.OrderCancelled
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import java.util.Collections

/**
 * 매칭 상태의 소유자. 한 실행자가 같은 마켓의 명령을 순차 호출해야 한다.
 *
 * 새 주문은 [prepareSubmit]으로 읽기 전용 후보를 만들고 [apply]에서만 반영한다.
 * 취소도 [prepareCancel]로 후보를 만든 뒤 [apply]에서만 주문장과 순번을 변경한다.
 */
class MatchingEngine {
    private val limitOrderMatcher = LimitOrderMatcher()
    private val marketOrderMatcher = MarketOrderMatcher()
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
            val orderIds = HashSet.newHashSet<OrderId>(market.orders.size)
            restoredBooks[market.marketId] = restoreOrderBook(market.orders, orderIds)
            if (orderIds.isNotEmpty()) restoredIdentities[market.marketId] = orderIds
        }
        orderBooks.putAll(restoredBooks)
        lastEngineSequences.putAll(restoredSequences)
        seenOrderIds.putAll(restoredIdentities)
        planToken = Any()
        checkpointRestored = true
    }

    private fun restoreOrderBook(
        orders: List<MatchingCheckpoint.Order>,
        orderIds: MutableSet<OrderId>,
    ): OrderBook {
        val book = OrderBook()
        var previous: MatchingCheckpoint.Order? = null
        for (order in orders) {
            require(orderIds.add(order.orderId)) { "duplicate checkpoint resting order" }
            if (previous != null) requireCheckpointPriority(previous, order)
            book.addRestingOrder(
                BookOrder(order.orderId, order.userId, order.side, order.price, order.originalQuantity, order.remainingQuantity),
            )
            previous = order
        }
        val bid = book.bestBid()
        val ask = book.bestAsk()
        require(bid == null || ask == null || bid < ask) { "checkpoint contains crossed books" }
        return book
    }

    private fun requireCheckpointPriority(
        previous: MatchingCheckpoint.Order,
        order: MatchingCheckpoint.Order,
    ) {
        if (previous.side != order.side) {
            require(previous.side == Side.BUY && order.side == Side.SELL) { "checkpoint bids must precede asks" }
            return
        }
        val inPriceOrder =
            when (order.side) {
                Side.BUY -> previous.price >= order.price
                Side.SELL -> previous.price <= order.price
            }
        require(inPriceOrder) { "checkpoint price priority is invalid" }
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
                book
                    .restingOrdersInPriorityOrder()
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
        val book = orderBooks[command.marketId]
        return when (command.orderType) {
            OrderType.LIMIT -> {
                val limitOrder = ValidatedLimitOrder.from(command)
                limitOrderMatcher.prepare(
                    command,
                    limitOrder,
                    book,
                    baseSequence = submitBaseSequence(command),
                    maxEvents = maxEvents,
                    planToken = planToken,
                )
            }

            OrderType.MARKET -> {
                val marketOrder = ValidatedMarketOrder.from(command)
                marketOrderMatcher.prepare(
                    command,
                    marketOrder,
                    book,
                    baseSequence = submitBaseSequence(command),
                    maxEvents = maxEvents,
                    planToken = planToken,
                )
            }
        }
    }

    private fun submitBaseSequence(command: SubmitOrderCommand): Long {
        validateNewOrderId(command)
        return lastSequence(command.marketId)
    }

    /** 후보 생성이 아닌 같은 마켓의 실제 처리가 기준 상태를 전진시킨다. */
    fun validate(plan: SubmitOrderPlan) {
        require(plan.belongsTo(planToken)) { "matching plan belongs to another engine" }
        val command = plan.command
        check(lastSequence(command.marketId) == plan.baseSequence) { "matching plan is stale or already applied" }
        val book = orderBooks[command.marketId]
        when (command.orderType) {
            OrderType.LIMIT -> {
                val limitOrder = ValidatedLimitOrder.from(command)
                validateSubmitResultHeader(plan)
                limitOrderMatcher.validate(plan, limitOrder, book)
            }

            OrderType.MARKET -> {
                val marketOrder = ValidatedMarketOrder.from(command)
                validateSubmitResultHeader(plan)
                marketOrderMatcher.validate(plan, marketOrder, book)
            }
        }
    }

    private fun validateSubmitResultHeader(plan: SubmitOrderPlan) {
        validateNewOrderId(plan.command)
        check(plan.events.isNotEmpty()) { "matching plan must contain an event" }
        check(plan.lastEngineSequence == Math.addExact(plan.baseSequence, plan.events.size.toLong())) { "invalid plan sequence range" }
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
            book.fillMaker(fill.orderId, fill.filledQuantity)
        }
        if (restingOrder != null) book.addRestingOrder(restingOrder)
        lastEngineSequences[command.marketId] = plan.lastEngineSequence
        return plan.events
    }

    fun prepareCancel(command: CancelOrderCommand): CancelOrderPlan {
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

    private fun validateNewOrderId(command: SubmitOrderCommand) {
        require(command.orderId !in seenOrderIds.getOrDefault(command.marketId, emptySet())) { "order already exists" }
    }

    private fun orderBook(marketId: MarketId): OrderBook = orderBooks.getOrPut(marketId) { OrderBook() }

    private fun lastSequence(marketId: MarketId): Long = lastEngineSequences[marketId] ?: 0L
}
