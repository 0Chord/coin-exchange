package com.exchange.core.benchmark

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.matching.command.SubmitOrderCommand
import com.exchange.core.matching.engine.MatchingEngine
import com.exchange.core.matching.engine.SubmitOrderPlan
import com.exchange.core.matching.event.MarketOrderTerminated
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Warmup
import java.util.concurrent.TimeUnit

/** 동일한 주문장에 시장가 주문을 적용하지 않고 후보 생성과 적용 직전 검증 비용을 각각 잰다. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 450, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 450, timeUnit = TimeUnit.MILLISECONDS)
@Fork(1)
open class MarketOrderPlanBenchmark {
    @Param("BUY", "SELL")
    lateinit var side: Side

    @Param("1", "8")
    var makerCount: Int = 0

    @Param("1", "100")
    var quantityPerMaker: Long = 0

    @Param("0", "100")
    var lastMakerRemainder: Long = 0

    @Param("false")
    var samePrice: Boolean = false

    private lateinit var engine: MatchingEngine
    private lateinit var command: SubmitOrderCommand
    private lateinit var plan: SubmitOrderPlan

    @Setup
    fun setUp() {
        engine = MatchingEngine()
        val marketId = MarketId("BTC-USDT")
        val makerSide = if (side == Side.BUY) Side.SELL else Side.BUY
        var quote = 0L
        repeat(makerCount) { index ->
            val offset = if (samePrice) 0 else index
            val price = if (side == Side.BUY) 100L + offset else 100L - offset
            val restingQuantity = if (index == makerCount - 1) quantityPerMaker + lastMakerRemainder else quantityPerMaker
            quote += price * quantityPerMaker
            engine.process(
                SubmitOrderCommand(
                    marketId,
                    OrderId("maker-$index"),
                    UserId("maker-$index"),
                    makerSide,
                    OrderType.LIMIT,
                    TimeInForce.GTC,
                    Price(price),
                    Quantity(restingQuantity),
                ),
            )
        }
        val fee = quote / 100
        val requested = Quantity(makerCount * quantityPerMaker)
        command =
            SubmitOrderCommand(
                marketId = marketId,
                orderId = OrderId("taker"),
                userId = UserId("taker"),
                side = side,
                orderType = OrderType.MARKET,
                timeInForce = TimeInForce.IOC,
                price = null,
                quantity = if (side == Side.SELL) requested else null,
                quoteBudget = if (side == Side.BUY) Amount(quote + fee) else null,
                marketDefinition = MarketDefinition(marketId, AssetId("BTC"), AssetId("USDT"), 0, marketOrderProtectionBps = 1_000),
                takerFeePartsPerMillion = 10_000,
            )
        plan = engine.prepareSubmit(command)
        engine.validate(plan)
        val end = plan.events.last() as MarketOrderTerminated
        check(plan.fills.size == makerCount && end.executedQuantity == requested)
        val lastFill = plan.fills.last()
        check(lastFill.remainingQuantity.value - lastFill.filledQuantity.value == lastMakerRemainder)
        check(end.executedQuoteAmount == Amount(quote) && end.actualFee == Amount(fee))
    }

    @Benchmark
    open fun prepare(): SubmitOrderPlan = engine.prepareSubmit(command)

    @Benchmark
    open fun validate() = engine.validate(plan)
}
