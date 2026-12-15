package com.exchange.core.api.trading.infrastructure.history

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeeCalculator
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.order.settlement.OrderFillSettlementCalculator
import com.exchange.core.trading.admission.OrderAdmissionCalculator
import com.exchange.core.trading.admission.OrderAdmissionInput
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.runtime.TradingState
import com.exchange.core.trading.settlement.OrderSettlementCalculator
import com.exchange.core.trading.settlement.SettlementLedgerTransactions
import java.time.Instant

internal class TradingHistoryFixture(
    historyStore: TradingHistoryStore? = null,
) {
    val market = MarketDefinition(MarketId("BTC-KRW"), AssetId("BTC"), AssetId("KRW"), 0)
    val policy = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate(1_000), FeeRate(2_000)))
    val time: Instant = Instant.parse("2026-10-29T01:02:03.123456789Z")
    private val fees = TradingFeeReserveCalculator()
    private val reservation = OrderReservationCalculator(fees)
    val state =
        TradingState(
            OrderAdmissionCalculator(reservation),
            OrderSettlementCalculator(
                OrderFillSettlementCalculator(TradingFeeCalculator(), fees),
                reservation,
                fees,
                SettlementLedgerTransactions(),
            ),
            historyStore = historyStore,
            historyBatchLimit = 3,
        )
    val batches = ArrayList<TradingHistoryBatch>()

    fun funding(
        user: String,
        asset: String,
        amount: Long,
    ) {
        val opening = OpeningBalance("fund-$user-$asset", UserId(user), AssetId(asset), Amount(amount))
        state.prepareDevelopmentBalance(opening, "ledger-${opening.preparationId}", time)
        val preparation = state.snapshot().preparations.last()
        batches.add(TradingHistoryBatch(nextOrdinal(), preparation = preparation, ledgerTransactions = listOf(preparation.transaction)))
    }

    fun admit(
        id: String,
        user: String,
        side: Side,
        quantity: Long = 2,
    ): AdmissionDecision {
        val input = order(id, user, side, quantity)
        val result = state.admit("request-$id", input, market, policy, "reserve-$id", time)
        val record = (result as? AdmissionDecision.Accepted)?.record
        batches.add(
            TradingHistoryBatch(
                nextOrdinal(),
                request = state.snapshot().requests.last(),
                admission = record,
                reservations = listOfNotNull(record?.candidate?.reservation),
                ledgerTransactions = listOfNotNull(record?.candidate?.reserveTransaction),
            ),
        )
        return result
    }

    fun execute(record: AdmissionRecord): TradingCompletion {
        val completion = state.executePending(record.sequence, time.plusNanos(789))
        batches.add(
            TradingHistoryBatch(
                nextOrdinal(),
                completion = completion,
                reservations = completion.settlement.reservationChanges.map { it.next },
                ledgerTransactions = completion.settlement.settlements.map { it.transaction },
            ),
        )
        return completion
    }

    fun completedTrade() {
        funding("seller", "BTC", 100)
        funding("buyer", "KRW", 100_000)
        execute((admit("sell", "seller", Side.SELL) as AdmissionDecision.Accepted).record)
        execute((admit("buy", "buyer", Side.BUY) as AdmissionDecision.Accepted).record)
        admit("rejected", "unfunded", Side.BUY)
    }

    fun order(
        id: String,
        user: String,
        side: Side,
        quantity: Long = 2,
    ) = OrderAdmissionInput(
        market.marketId,
        OrderId(id),
        UserId(user),
        side,
        OrderType.LIMIT,
        TimeInForce.GTC,
        Price(1_000),
        Quantity(quantity),
    )

    private fun nextOrdinal(): Long = batches.size.toLong() + 1
}

/** 정상 생성과 복사 경로를 통과할 수 없는 손상 레코드로 저장 직전의 방어를 검사한다. */
internal fun AdmissionRecord.withInvalidSequence(): AdmissionRecord =
    AdmissionRecord::class.java
        .getDeclaredConstructor(Long::class.javaPrimitiveType, candidate.javaClass)
        .newInstance(0L, candidate)
