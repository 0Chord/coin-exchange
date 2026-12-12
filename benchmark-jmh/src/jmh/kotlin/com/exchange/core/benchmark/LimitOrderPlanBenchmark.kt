package com.exchange.core.benchmark

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.engine.BoundedSubmitPreparation
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.matching.event.LimitOrderTerminated
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Warmup
import java.util.concurrent.TimeUnit

/** Prepares one bounded matching plan from a fixed in-memory book. No orders are applied during measurement. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(2)
open class LimitOrderPlanBenchmark {
    @Param
    lateinit var scenario: Scenario

    private val marketId = MarketId("BTC-USDT")
    private lateinit var engine: MatchingEngine
    private lateinit var taker: SubmitOrderCommand
    private lateinit var plan: SubmitOrderPlan

    @Setup(Level.Trial)
    fun setUp() {
        engine = MatchingEngine()
        val makerIds = (1..scenario.makerCount).map { OrderId("maker-$it") }
        for ((index, makerId) in makerIds.withIndex()) {
            val price = 100L + index / scenario.makersPerLevel
            engine.process(order(makerId, Side.SELL, TimeInForce.GTC, price, quantity = 1))
        }
        engine.process(order(OrderId("out-of-limit-maker"), Side.SELL, TimeInForce.GTC, price = 110, quantity = 1))
        val requested = scenario.makerCount.toLong() + if (scenario.insufficient || scenario.makerCount == 0) 1 else 0
        taker = order(OrderId("taker"), Side.BUY, scenario.timeInForce, price = 109, quantity = requested)

        val originalBook = engine.restingOrders(marketId)
        val originalSequence = engine.lastEngineSequence(marketId)
        plan = (prepareLimitPlan() as BoundedSubmitPreparation.Prepared).plan
        engine.validate(plan)
        val trades = plan.events.filterIsInstance<TradeExecuted>()
        check(trades.map { it.makerOrderId } == if (scenario.insufficient) emptyList() else makerIds)
        val expectedFilled = if (scenario.insufficient) 0L else scenario.makerCount.toLong()
        check(trades.sumOf { it.quantity.value } == expectedFilled)
        val terminations = plan.events.filterIsInstance<LimitOrderTerminated>()
        if (scenario == Scenario.GTC_REST_0) {
            val entered = plan.events.single() as OrderEnteredBook
            check(entered.remainingQuantity.value == requested)
        } else if (scenario.timeInForce == TimeInForce.GTC) {
            check(terminations.isEmpty() && plan.events.size == trades.size)
        } else {
            val termination = terminations.single()
            check(plan.events.size == trades.size + 1 && termination.timeInForce == scenario.timeInForce)
            check(termination.filledQuantity.value == expectedFilled && termination.cancelledQuantity.value == requested - expectedFilled)
        }
        check(engine.restingOrders(marketId) == originalBook && engine.lastEngineSequence(marketId) == originalSequence)
    }

    @Benchmark
    open fun prepareLimitPlan(): BoundedSubmitPreparation = engine.prepareSubmitBounded(taker, maxEvents = 64)

    @Benchmark
    open fun validateLimitPlan() = engine.validate(plan)

    private fun order(
        orderId: OrderId,
        side: Side,
        timeInForce: TimeInForce,
        price: Long,
        quantity: Long,
    ): SubmitOrderCommand =
        SubmitOrderCommand(
            marketId = marketId,
            orderId = orderId,
            userId = UserId("user-${orderId.value}"),
            side = side,
            orderType = OrderType.LIMIT,
            timeInForce = timeInForce,
            price = Price(price),
            quantity = Quantity(quantity),
        )

    enum class Scenario(
        val timeInForce: TimeInForce,
        val makerCount: Int,
        val insufficient: Boolean = false,
        val makersPerLevel: Int = 1,
    ) {
        GTC_REST_0(TimeInForce.GTC, 0),
        GTC_FULL_1(TimeInForce.GTC, 1),
        IOC_FULL_1(TimeInForce.IOC, 1),
        FOK_FULL_1(TimeInForce.FOK, 1),
        GTC_FULL_8(TimeInForce.GTC, 8),
        IOC_FULL_8(TimeInForce.IOC, 8),
        IOC_FULL_32(TimeInForce.IOC, 32, makersPerLevel = 4),
        FOK_FULL_8(TimeInForce.FOK, 8),
        FOK_SHORT_8(TimeInForce.FOK, 8, insufficient = true),
    }
}
