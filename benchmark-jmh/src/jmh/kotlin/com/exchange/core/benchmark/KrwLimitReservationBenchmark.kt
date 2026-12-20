package com.exchange.core.benchmark

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.Side
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.reservation.ReservationRequirement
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

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(2)
open class KrwLimitReservationBenchmark {
    @Param("BTC", "PEPE")
    lateinit var asset: String

    @Param("fixed", "tiered")
    lateinit var policy: String

    private val calculator = OrderReservationCalculator(TradingFeeReserveCalculator())
    private val fees =
        TradingFeePolicySnapshot(
            FeeProductType.SPOT,
            FeeTier.NORMAL,
            1,
            MakerTakerFeeRates(FeeRate(333), FeeRate(333)),
        )
    private lateinit var market: MarketDefinition
    private lateinit var prices: Array<Price>
    private lateinit var quantities: Array<Quantity>
    private var index = 0

    @Setup
    fun setUp() {
        val btc = asset == "BTC"
        val step = if (btc) 100_000_000_000L else 10L
        val firstPrice = if (btc) 10_000_000_000_000_000L else 6_000L
        val firstQuantity = if (btc) 5_000L else 83_333_334L
        val tiered = policy == "tiered"
        val rules =
            OrderRules.initial(
                AssetId("KRW"),
                8,
                listOf(
                    PriceTickBand(1, 1),
                    PriceTickBand(1_000, 10),
                    PriceTickBand(10_000_000_000, 100_000_000),
                    PriceTickBand(500_000_000_000, 500_000_000),
                    PriceTickBand(100_000_000_000_000, 100_000_000_000),
                ),
                500_000_000_000,
                100_000_000_000_000_000,
            )
        market =
            MarketDefinition(
                MarketId("$asset-KRW"),
                AssetId(asset),
                AssetId("KRW"),
                if (btc) 8 else 0,
                priceTick = if (tiered) (if (btc) 100_000_000L else 1L) else step,
                quantityStep = 1,
                rules = if (tiered) rules else OrderRules.fixed(step),
            )
        prices = Array(64) { Price(firstPrice + it * step) }
        quantities = Array(64) { Quantity(firstQuantity + it) }
    }

    @Benchmark
    fun reserveLimitBuy(): ReservationRequirement {
        index = (index + 1) and 63
        return calculator.calculate(market, Side.BUY, prices[index], quantities[index], fees)
    }
}
