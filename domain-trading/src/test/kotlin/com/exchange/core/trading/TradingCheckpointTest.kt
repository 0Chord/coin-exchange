package com.exchange.core.trading

import com.exchange.core.common.Amount
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalanceConflictException
import com.exchange.core.ledger.reconciliation.LedgerReconciliation
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.matching.engine.MatchingCheckpoint
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.Side
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.trading.TradingStateFixtures.admit
import com.exchange.core.trading.TradingStateFixtures.balance
import com.exchange.core.trading.TradingStateFixtures.btc
import com.exchange.core.trading.TradingStateFixtures.buyer
import com.exchange.core.trading.TradingStateFixtures.fund
import com.exchange.core.trading.TradingStateFixtures.market
import com.exchange.core.trading.TradingStateFixtures.order
import com.exchange.core.trading.TradingStateFixtures.seller
import com.exchange.core.trading.TradingStateFixtures.state
import com.exchange.core.trading.TradingStateFixtures.time
import com.exchange.core.trading.TradingStateFixtures.usdt
import com.exchange.core.trading.TradingStateFixtures.zeroPolicy
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.history.AdmissionDecision
import com.exchange.core.trading.history.AdmissionRecord
import com.exchange.core.trading.history.AdmissionRequestRecord
import com.exchange.core.trading.history.BalancePreparationRecord
import com.exchange.core.trading.history.TradingCompletion
import com.exchange.core.trading.history.TradingHistoryBatch
import com.exchange.core.trading.history.TradingHistoryStore
import com.exchange.core.trading.history.TradingHistoryValues
import com.exchange.core.trading.history.TradingHistoryWatermarks
import com.exchange.core.trading.history.checkpoint.TradingCheckpoint
import com.exchange.core.trading.request.TradingBalanceKey
import com.exchange.core.trading.runtime.TradingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TradingCheckpointTest {
    @Test
    fun `부분 매도 예약의 최신 수수료 나머지를 복구하면 다음 체결의 수수료와 잔고가 같다`() {
        val scenario = partialMakerCheckpoint(Side.SELL)
        val recoveredHistory = CheckpointHistory()
        val recovered = state(recoveredHistory)
        recoveredHistory.load(scenario.history)

        recovered.restoreCheckpoint(scenario.checkpoint)

        assertFalse(recovered.isBlocked)
        assertEquals(scenario.reservation, recovered.checkpoint().reservations.single())
        val expected = completePartialSeller(scenario.original)
        val actual = completePartialSeller(recovered)
        val expectedSettlement = expected.settlement.settlements.single()
        val actualSettlement = actual.settlement.settlements.single()
        val actualMaker = actualSettlement.makerPlan
        assertEquals(Amount(1), actualMaker.actualFeeAmount)
        assertEquals(FeeRemainder(20_000), actualMaker.updatedReservation.feeRemainder)
        assertEquals(expected.matchingResult, actual.matchingResult)
        assertEquals(expectedSettlement.execution, actualSettlement.execution)
        assertEquals(expectedSettlement.makerPlan, actualSettlement.makerPlan)
        assertEquals(expectedSettlement.takerPlan, actualSettlement.takerPlan)
        assertEquals(expectedSettlement.transaction.postings, actualSettlement.transaction.postings)
        assertEquals(expected.settlement.balanceChanges, actual.settlement.balanceChanges)
        assertEquals(expected.settlement.reservationChanges, actual.settlement.reservationChanges)
        assertEquals(scenario.original.checkpoint().balances, recovered.checkpoint().balances)
        assertEquals(balance(seller, usdt, 101), recovered.checkpoint().balances.single { it.userId == seller && it.assetId == usdt })
    }

    @Test
    fun `부분 매도 예약의 수수료 나머지만 영으로 바꾸면 잔고 설치 전에 복구를 거절한다`() {
        val scenario = partialMakerCheckpoint(Side.SELL)
        assertEquals(FeeRemainder(510_000), scenario.reservation.feeRemainder)
        val changed = scenario.reservation.copy(feeRemainder = FeeRemainder.ZERO)

        assertCheckpointRejected(scenario.history, copy(scenario.checkpoint, reservations = listOf(changed)))
    }

    @Test
    fun `부분 매수 예약의 수수료 예약액을 유지하는 나머지 변조도 복구를 거절한다`() {
        val scenario = partialMakerCheckpoint(Side.BUY)
        assertEquals(FeeRemainder(510_000), scenario.reservation.feeRemainder)
        assertEquals(Amount(2), scenario.reservation.remainingFeeReserveAmount)
        assertEquals(Amount(53), scenario.reservation.remainingAmount)
        val changed = scenario.reservation.copy(feeRemainder = FeeRemainder(500_000))

        assertCheckpointRejected(scenario.history, copy(scenario.checkpoint, reservations = listOf(changed)))
    }

    @Test
    fun `활성 예약을 주문장과 승인에서 지우고 hold까지 맞춰도 영속 이력에 남으면 복구를 거절한다`() {
        val scenario = partialMakerCheckpoint(Side.SELL)
        val checkpoint = scenario.checkpoint
        val omitted =
            copy(
                checkpoint,
                balances =
                    checkpoint.balances.map {
                        if (it.userId == seller && it.assetId == btc) {
                            it.copy(available = Amount(it.available.value + it.hold.value), hold = Amount.ZERO)
                        } else {
                            it
                        }
                    },
                admissions = emptyList(),
                reservations = emptyList(),
                completions = emptyList(),
                matching =
                    MatchingCheckpoint(
                        checkpoint.matching.markets.map {
                            MatchingCheckpoint.Market(it.marketId, it.lastEngineSequence, emptyList())
                        },
                    ),
            )

        assertCheckpointRejected(scenario.history, omitted)
    }

    @Test
    fun `active checkpoint resumes a partial maker and pending taker with original fees FIFO and cold first results`() {
        val history = CheckpointHistory()
        val original = state(history)
        val rejectedOrder = order("arbitrary:거절🚀", buyer, Side.BUY, 51, 1)
        val rejected = original.admit("retry:거절🚀", rejectedOrder, market, zeroPolicy, "rejected-ledger", time)
        assertIs<AdmissionDecision.Rejected>(rejected)
        val nextSeller = UserId("S2")
        val policy = zeroPolicy.copy(feeRates = MakerTakerFeeRates(FeeRate(5_000), FeeRate(10_000)))
        fund(original, buyer, usdt, 1_000)
        fund(original, seller, btc, 1)
        fund(original, nextSeller, btc, 5)
        val initialSell = admit(original, order("S1", seller, Side.SELL, 51, 1), policy = policy)
        original.executePending(initialSell.record.sequence, time.plusSeconds(1))
        val firstBuy = admit(original, order("B1", buyer, Side.BUY, 51, 5), policy = policy)
        val firstCompletion = original.executePending(firstBuy.record.sequence, time.plusSeconds(2))
        val secondBuy = admit(original, order("B2", buyer, Side.BUY, 51, 2), policy = policy)
        original.executePending(secondBuy.record.sequence, time.plusSeconds(3))
        val pending = admit(original, order("S2", nextSeller, Side.SELL, 51, 5), policy = policy.copy(scheduleVersion = 2))
        history.forbidScans = true

        val checkpoint = original.checkpoint()
        val recoveredHistory = CheckpointHistory()
        val recovered = state(recoveredHistory)
        recoveredHistory.load(history)
        recoveredHistory.forbidScans = true
        recovered.restoreCheckpoint(checkpoint)

        assertEquals(3, checkpoint.admissions.size)
        assertEquals(2, checkpoint.completions.size)
        assertEquals(listOf(pending.record.sequence), checkpoint.pendingAdmissionSequences)
        assertEquals(0, original.historyRetention().stagedBatches)
        assertEquals(checkpoint.historyOrdinal, original.historyRetention().durableOrdinal)
        assertEquals(original.book(market.marketId), recovered.book(market.marketId))
        val restoredCheckpoint = recovered.checkpoint()
        val restoredBuy = restoredCheckpoint.admissions.single { it.sequence == firstBuy.record.sequence }
        assertSame(restoredBuy, restoredCheckpoint.completions.single { it.admission.sequence == firstBuy.record.sequence }.admission)
        val currentBuy = restoredCheckpoint.reservations.single { it.orderId == OrderId("B1") }
        assertEquals(FeeRemainder(510_000), currentBuy.feeRemainder)
        assertEquals(Amount(207), currentBuy.remainingAmount)
        assertEquals(policy, currentBuy.feePolicySnapshot)
        assertEquals(rejected, recovered.admit("retry:거절🚀", rejectedOrder, market, policy, "changed-ledger", time.plusSeconds(9)))
        assertEquals(
            OrderAdmissionResult.Reason.REQUEST_CONTENT_CONFLICT,
            assertIs<AdmissionDecision.Rejected>(
                recovered.admit("retry:거절🚀", rejectedOrder.copy(quantity = Quantity(2)), market, policy, "other-ledger", time),
            ).reason,
        )
        assertTrue(fund(recovered, seller, btc, 1).alreadyPrepared)
        assertFailsWith<OpeningBalanceConflictException> { fund(recovered, seller, btc, 1, preparationId = "new-funding") }
        assertFalse(recovered.isBlocked)

        val expected = original.executePending(pending.record.sequence, time.plusSeconds(4))
        val actual = recovered.executePending(pending.record.sequence, time.plusSeconds(4))

        assertEquals(expected.matchingResult, actual.matchingResult)
        assertEquals(listOf(OrderId("B1"), OrderId("B2")), actual.settlement.settlements.map { it.execution.makerOrderId })
        assertEquals(
            Amount(1),
            actual.settlement.settlements
                .first()
                .makerPlan.actualFeeAmount,
        )
        assertEquals(
            FeeRemainder(530_000),
            actual.settlement.settlements
                .first()
                .makerPlan.updatedReservation.feeRemainder,
        )
        assertEquals(original.book(market.marketId), recovered.book(market.marketId))
        assertEquals(original.checkpoint().balances, recovered.checkpoint().balances)
        assertEquals(
            firstCompletion.matchingResult,
            recovered.executePending(firstBuy.record.sequence, time.plusSeconds(99)).matchingResult,
        )
        val duplicate = recovered.admit("another-request", initialSell.record.candidate.order, market, policy, "another-ledger", time)
        assertEquals(OrderAdmissionResult.Reason.DUPLICATE_ORDER, assertIs<AdmissionDecision.Rejected>(duplicate).reason)
    }

    @Test
    fun `terminal history stays outside live checkpoint while empty books retain sequences and exact replay`() {
        val history = CheckpointHistory()
        val original = state(history)
        fund(original, seller, btc, 20)
        fund(original, buyer, usdt, 2_000)
        var firstSequence = 0L
        repeat(20) { index ->
            val sell = admit(original, order("S:$index", seller, Side.SELL, 100, 1))
            if (index == 0) firstSequence = sell.record.sequence
            original.executePending(sell.record.sequence, time)
            val buy = admit(original, order("B:$index", buyer, Side.BUY, 100, 1))
            original.executePending(buy.record.sequence, time)
        }
        history.forbidScans = true
        val checkpoint = original.checkpoint()
        val recoveredHistory = CheckpointHistory()
        val recovered = state(recoveredHistory)
        recoveredHistory.load(history)
        recoveredHistory.forbidScans = true

        recovered.restoreCheckpoint(checkpoint)

        assertEquals(emptyList(), checkpoint.admissions)
        assertEquals(emptyList(), checkpoint.reservations)
        assertEquals(emptyList(), checkpoint.completions)
        assertEquals(40L, checkpoint.lastAdmissionSequence)
        assertEquals(40L, recovered.lastEngineSequence(market.marketId))
        assertEquals(history.findCompletion(firstSequence)!!.matchingResult, recovered.executePending(firstSequence, time).matchingResult)
        val next = admit(recovered, order("new-buy", seller, Side.BUY, 100, 1))
        assertEquals(41L, next.record.sequence)
        assertEquals(41L, recovered.executePending(next.record.sequence, time).matchingResult.firstEngineSequence)
        assertEquals(balance(seller, btc, 0), recovered.checkpoint().balances.single { it.userId == seller && it.assetId == btc })
    }

    @Test
    fun `terminal checkpoint rejects an admission sequence reset to zero`() {
        assertTerminalCheckpointRejected { checkpoint -> copy(checkpoint, lastSequence = 0) }
    }

    @Test
    fun `terminal checkpoint rejects an admission sequence below durable history`() {
        assertTerminalCheckpointRejected { checkpoint -> copy(checkpoint, lastSequence = checkpoint.lastAdmissionSequence - 1) }
    }

    @Test
    fun `terminal checkpoint rejects an admission sequence above durable history`() {
        assertTerminalCheckpointRejected { checkpoint -> copy(checkpoint, lastSequence = checkpoint.lastAdmissionSequence + 1) }
    }

    @Test
    fun `terminal checkpoint rejects an omitted empty market`() {
        assertTerminalCheckpointRejected { checkpoint -> copy(checkpoint, matching = MatchingCheckpoint(emptyList())) }
    }

    @Test
    fun `terminal checkpoint rejects a market sequence below durable completions`() {
        assertTerminalCheckpointRejected { checkpoint ->
            val market = checkpoint.matching.markets.single()
            val staleMarket = MatchingCheckpoint.Market(market.marketId, market.lastEngineSequence - 1, emptyList())
            copy(checkpoint, matching = MatchingCheckpoint(listOf(staleMarket)))
        }
    }

    @Test
    fun `terminal checkpoint rejects a market sequence above durable completions`() {
        assertTerminalCheckpointRejected { checkpoint ->
            val market = checkpoint.matching.markets.single()
            val advancedMarket = MatchingCheckpoint.Market(market.marketId, market.lastEngineSequence + 1, emptyList())
            copy(checkpoint, matching = MatchingCheckpoint(listOf(advancedMarket)))
        }
    }

    @Test
    fun `terminal checkpoint rejects a market absent from durable completions`() {
        assertTerminalCheckpointRejected { checkpoint ->
            val inventedMarket = MatchingCheckpoint.Market(MarketId("ETH-USDT"), 1, emptyList())
            copy(checkpoint, matching = MatchingCheckpoint(checkpoint.matching.markets + inventedMarket))
        }
    }

    @Test
    fun `empty genesis and funding-only checkpoints recover without market sequences`() {
        for (withFunding in listOf(false, true)) {
            val history = CheckpointHistory()
            val original = state(history)
            if (withFunding) fund(original, buyer, usdt, 100)
            history.forbidScans = true
            val checkpoint = original.checkpoint()
            val recoveredHistory = CheckpointHistory()
            val recovered = state(recoveredHistory)
            recoveredHistory.load(history)
            recoveredHistory.forbidScans = true

            recovered.restoreCheckpoint(checkpoint)

            assertEquals(0L, checkpoint.lastAdmissionSequence)
            assertEquals(emptyList(), checkpoint.matching.markets)
            assertEquals(checkpoint.balances, recovered.checkpoint().balances)
            assertEquals(0L, recovered.lastEngineSequence(market.marketId))
            assertFalse(recovered.isBlocked)
        }
    }

    @Test
    fun `입금만 한 체크포인트의 사용 가능 잔고를 늘리면 설치 전에 복구를 거절한다`() {
        assertFundingCheckpointRejected { checkpoint ->
            copy(checkpoint, balances = listOf(balance(buyer, usdt, 101)))
        }
    }

    @Test
    fun `입금만 한 체크포인트의 사용 가능 잔고를 줄이면 설치 전에 복구를 거절한다`() {
        assertFundingCheckpointRejected { checkpoint ->
            copy(checkpoint, balances = listOf(balance(buyer, usdt, 99)))
        }
    }

    @Test
    fun `입금만 한 체크포인트의 잔고와 사용 계정을 함께 지워도 복구를 거절한다`() {
        assertFundingCheckpointRejected { checkpoint ->
            copy(checkpoint, balances = emptyList(), usedBalances = emptyList())
        }
    }

    @Test
    fun `영속 원장에 없는 영 잔고와 사용 계정을 함께 더해도 복구를 거절한다`() {
        assertFundingCheckpointRejected { checkpoint ->
            val unknownUser = UserId("unfunded")
            copy(
                checkpoint,
                balances = checkpoint.balances + balance(unknownUser, usdt, 0),
                usedBalances = checkpoint.usedBalances + TradingBalanceKey(unknownUser, usdt),
            )
        }
    }

    @Test
    fun `pending admission checkpoint recovers before its market has any completion`() {
        val history = CheckpointHistory()
        val original = state(history)
        fund(original, buyer, usdt, 100)
        val pending = admit(original, order("pending-buy", buyer, Side.BUY, 100, 1))
        history.forbidScans = true
        val checkpoint = original.checkpoint()
        val recoveredHistory = CheckpointHistory()
        val recovered = state(recoveredHistory)
        recoveredHistory.load(history)
        recoveredHistory.forbidScans = true

        recovered.restoreCheckpoint(checkpoint)

        assertEquals(1L, checkpoint.lastAdmissionSequence)
        assertEquals(emptyList(), checkpoint.matching.markets)
        assertEquals(0L, recovered.lastEngineSequence(market.marketId))
        assertFalse(recovered.isBlocked)
        assertEquals(1L, recovered.executePending(pending.record.sequence, time).matchingResult.firstEngineSequence)
    }

    @Test
    fun `invalid hold FIFO status duplicates and sequence checkpoints block before live values are installed`() {
        val history = CheckpointHistory()
        val original = state(history)
        fund(original, buyer, usdt, 1_000)
        val first = admit(original, order("B1", buyer, Side.BUY, 100, 2))
        original.executePending(first.record.sequence, time)
        val second = admit(original, order("B2", buyer, Side.BUY, 100, 2))
        original.executePending(second.record.sequence, time)
        val checkpoint = original.checkpoint()
        val marketEntry = checkpoint.matching.markets.single()
        val reversedBook = MatchingCheckpoint.Market(marketEntry.marketId, 2, marketEntry.orders.reversed())
        val staleSequence = MatchingCheckpoint.Market(marketEntry.marketId, 1, marketEntry.orders)
        val invalid =
            listOf(
                copy(checkpoint, balances = checkpoint.balances.map { it.copy(hold = Amount(it.hold.value + 1)) }),
                copy(checkpoint, balances = checkpoint.balances + checkpoint.balances.first()),
                copy(checkpoint, usedBalances = emptyList()),
                copy(checkpoint, pending = listOf(first.record.sequence)),
                copy(checkpoint, reservations = checkpoint.reservations.map { it.copy(remainingAmount = Amount(1)) }),
                copy(checkpoint, completions = checkpoint.completions + checkpoint.completions.first()),
                copy(checkpoint, matching = MatchingCheckpoint(listOf(reversedBook))),
                copy(checkpoint, matching = MatchingCheckpoint(listOf(staleSequence))),
                copy(checkpoint, lastSequence = 1),
            )
        for (bad in invalid) {
            val recoveredHistory = CheckpointHistory()
            val recovered = state(recoveredHistory)
            recoveredHistory.load(history)
            assertFailsWith<RuntimeException> { recovered.restoreCheckpoint(bad) }
            assertTrue(recovered.isBlocked)
            assertEquals(0, installedBalanceCount(recovered))
            assertFailsWith<IllegalStateException> { recovered.snapshot() }
        }
    }

    @Test
    fun `restore requires an empty owner and exact external history ordinal and cannot restart blocked owners`() {
        val history = CheckpointHistory()
        val original = state(history)
        fund(original, buyer, usdt, 100)
        val checkpoint = original.checkpoint()
        val missingHistory = state(CheckpointHistory())
        assertFailsWith<IllegalStateException> { missingHistory.restoreCheckpoint(checkpoint) }
        assertTrue(missingHistory.isBlocked)
        assertFailsWith<IllegalStateException> { missingHistory.restoreCheckpoint(checkpoint) }
        assertFailsWith<IllegalStateException> { missingHistory.checkpoint() }
        assertFailsWith<IllegalStateException> { original.restoreCheckpoint(checkpoint) }
        assertTrue(original.isBlocked)
        assertFailsWith<IllegalStateException> { state().checkpoint() }
    }

    @Test
    fun `checkpoint lists are immutable and restoration canonicalizes separately decoded admission objects`() {
        val history = CheckpointHistory()
        val original = state(history)
        fund(original, buyer, usdt, 100)
        val accepted = admit(original, order("B1", buyer, Side.BUY, 100, 1))
        original.executePending(accepted.record.sequence, time)
        val source = original.checkpoint()
        val copiedAdmission = CheckpointHistory.copyAdmission(source.admissions.single())
        val admissionList = mutableListOf(copiedAdmission)
        val checkpoint =
            TradingCheckpoint(
                source.balances,
                source.usedBalances,
                admissionList,
                source.reservations,
                source.pendingAdmissionSequences,
                source.completions,
                source.lastAdmissionSequence,
                source.historyOrdinal,
                source.matching,
            )
        admissionList.clear()
        assertEquals(1, checkpoint.admissions.size)
        assertNotSame(checkpoint.admissions.single(), checkpoint.completions.single().admission)
        assertFailsWith<UnsupportedOperationException> { (checkpoint.admissions as MutableList<AdmissionRecord>).clear() }
        val restoredHistory = CheckpointHistory()
        val restored = state(restoredHistory)
        restoredHistory.load(history)

        restored.restoreCheckpoint(checkpoint)

        val again = restored.checkpoint()
        assertSame(again.admissions.single(), again.completions.single().admission)
    }

    private data class PartialMakerCheckpoint(
        val original: TradingState,
        val history: CheckpointHistory,
        val checkpoint: TradingCheckpoint,
        val reservation: OrderReservation,
    )

    private fun partialMakerCheckpoint(side: Side): PartialMakerCheckpoint {
        val history = CheckpointHistory()
        val original = state(history)
        val policy = zeroPolicy.copy(feeRates = MakerTakerFeeRates(FeeRate(10_000), FeeRate(10_000)))
        fund(original, seller, btc, 2)
        fund(original, buyer, usdt, 1_000)
        val makerUser = if (side == Side.SELL) seller else buyer
        val takerUser = if (side == Side.SELL) buyer else seller
        val takerSide = if (side == Side.SELL) Side.BUY else Side.SELL
        val maker = admit(original, order("partial-maker", makerUser, side, 51, 2), policy = policy)
        original.executePending(maker.record.sequence, time)
        val taker = admit(original, order("first-taker", takerUser, takerSide, 51, 1), policy = policy)
        val first = original.executePending(taker.record.sequence, time.plusSeconds(1))
        assertEquals(
            Amount.ZERO,
            first.settlement.settlements
                .single()
                .makerPlan.actualFeeAmount,
        )
        val checkpoint = original.checkpoint()
        val current = checkpoint.reservations.single()
        assertEquals(FeeRemainder.ZERO, maker.record.candidate.reservation.feeRemainder)
        assertEquals(FeeRemainder(510_000), current.feeRemainder)
        assertEquals(Quantity(1), current.remainingQuantity)
        assertEquals(current, history.reservations().single { it.orderId == current.orderId })
        return PartialMakerCheckpoint(original, history, checkpoint, current)
    }

    private fun completePartialSeller(owner: TradingState): TradingCompletion {
        val policy = zeroPolicy.copy(feeRates = MakerTakerFeeRates(FeeRate(10_000), FeeRate(10_000)))
        val taker = admit(owner, order("second-taker", buyer, Side.BUY, 51, 1), policy = policy)
        return owner.executePending(taker.record.sequence, time.plusSeconds(2))
    }

    private fun assertCheckpointRejected(
        history: CheckpointHistory,
        checkpoint: TradingCheckpoint,
    ) {
        val recoveredHistory = CheckpointHistory()
        val recovered = state(recoveredHistory)
        recoveredHistory.load(history)

        assertFailsWith<RuntimeException> { recovered.restoreCheckpoint(checkpoint) }

        assertTrue(recovered.isBlocked)
        assertEquals(0, installedBalanceCount(recovered))
        assertFailsWith<IllegalStateException> { recovered.snapshot() }
    }

    private fun assertFundingCheckpointRejected(mutate: (TradingCheckpoint) -> TradingCheckpoint) {
        val history = CheckpointHistory()
        val original = state(history)
        fund(original, buyer, usdt, 100)
        val checkpoint = original.checkpoint()
        assertEquals(listOf(balance(buyer, usdt, 100)), checkpoint.balances)

        assertCheckpointRejected(history, mutate(checkpoint))
    }

    private fun assertTerminalCheckpointRejected(mutate: (TradingCheckpoint) -> TradingCheckpoint) {
        val history = CheckpointHistory()
        val original = state(history)
        fund(original, seller, btc, 2)
        fund(original, buyer, usdt, 200)
        repeat(2) { index ->
            val sell = admit(original, order("terminal-sell-$index", seller, Side.SELL, 100, 1))
            original.executePending(sell.record.sequence, time)
            val buy = admit(original, order("terminal-buy-$index", buyer, Side.BUY, 100, 1))
            original.executePending(buy.record.sequence, time)
        }
        val checkpoint = original.checkpoint()
        assertEquals(4L, checkpoint.lastAdmissionSequence)
        assertEquals(emptyList(), checkpoint.admissions)
        assertEquals(emptyList(), checkpoint.completions)
        assertEquals(
            emptyList(),
            checkpoint.matching.markets
                .single()
                .orders,
        )
        val recoveredHistory = CheckpointHistory()
        val recovered = state(recoveredHistory)
        recoveredHistory.load(history)

        assertFailsWith<RuntimeException> { recovered.restoreCheckpoint(mutate(checkpoint)) }

        assertTrue(recovered.isBlocked)
        assertEquals(0, installedBalanceCount(recovered))
        assertFailsWith<IllegalStateException> { recovered.snapshot() }
    }

    private fun installedBalanceCount(state: TradingState): Int = admissionBook(state).installedBalances().size

    private fun copy(
        checkpoint: TradingCheckpoint,
        balances: List<Balance> = checkpoint.balances,
        usedBalances: List<TradingBalanceKey> = checkpoint.usedBalances,
        admissions: List<AdmissionRecord> = checkpoint.admissions,
        reservations: List<OrderReservation> = checkpoint.reservations,
        pending: List<Long> = checkpoint.pendingAdmissionSequences,
        completions: List<TradingCompletion> = checkpoint.completions,
        matching: MatchingCheckpoint = checkpoint.matching,
        lastSequence: Long = checkpoint.lastAdmissionSequence,
    ) = TradingCheckpoint(
        balances,
        usedBalances,
        admissions,
        reservations,
        pending,
        completions,
        lastSequence,
        checkpoint.historyOrdinal,
        matching,
    )
}

/** 외부에서 복사한 영속 세대를 모델링하고 전체 이력 순회를 금지하는 도메인 테스트다. */
private class CheckpointHistory : TradingHistoryStore {
    private val batches = mutableListOf<TradingHistoryBatch>()
    private val requests = linkedMapOf<Pair<UserId, String>, AdmissionRequestRecord>()
    private val admissions = linkedMapOf<Long, AdmissionRecord>()
    private val orderIndex = hashMapOf<Pair<MarketId, OrderId>, Long>()
    private val completions = linkedMapOf<Long, TradingCompletion>()
    private val preparations = linkedMapOf<String, BalancePreparationRecord>()
    private val reservations = linkedMapOf<Pair<MarketId, OrderId>, OrderReservation>()
    private val activeReservations = linkedMapOf<Pair<MarketId, OrderId>, OrderReservation>()
    private val transactions = linkedMapOf<String, LedgerTransaction>()
    private val sources = hashSetOf<String>()
    private var recoveryBalanceIndex = emptyList<Balance>()
    var forbidScans = false
    override var durableOrdinal = 0L
        private set

    override fun append(batch: TradingHistoryBatch) {
        check(batch.ordinal == batches.size.toLong() + 1)
        batches.add(batch)
        batch.request?.let { requests[it.order.userId to it.requestId] = it }
        batch.admission?.let {
            admissions[it.sequence] = copyAdmission(it)
            orderIndex[it.candidate.order.marketId to it.candidate.order.orderId] = it.sequence
        }
        batch.completion?.let { completions[it.admission.sequence] = it }
        batch.preparation?.let { preparations[it.result.opening.preparationId] = it }
        batch.reservations.forEach {
            val key = it.marketId to it.orderId
            reservations[key] = it
            if (it.status == OrderReservationStatus.ACTIVE) activeReservations[key] = it else activeReservations.remove(key)
        }
        batch.ledgerTransactions.forEach {
            transactions[it.ledgerTransactionId] = it
            sources.add(it.sourceEventId)
        }
        recoveryBalanceIndex = LedgerReconciliation().reconstructBalances(transactions.values.asSequence())
    }

    fun load(source: CheckpointHistory) {
        source.batches.forEach(::append)
        flush()
    }

    override fun flush(): Long = batches.size.toLong().also { durableOrdinal = it }

    override fun findRequest(
        userId: UserId,
        requestId: String,
    ) = requests[userId to requestId]

    override fun findAdmission(
        marketId: MarketId,
        orderId: OrderId,
    ) = orderIndex[marketId to orderId]?.let(::findAdmission)

    override fun findAdmission(sequence: Long) = admissions[sequence]?.let(::copyAdmission)

    override fun findCompletion(sequence: Long) =
        completions[sequence]?.let {
            TradingHistoryValues.completion(copyAdmission(it.admission), it.executionId, it.occurredAt, it.matchingResult, it.settlement)
        }

    override fun findPreparation(preparationId: String) = preparations[preparationId]

    override fun containsTransactionId(id: String) = id in transactions

    override fun containsSourceEventId(id: String) = id in sources

    override fun requests() = scan(requests.values)

    override fun admissions() = scan(admissions.values)

    override fun completions() = scan(completions.values)

    override fun recoveryWatermarks(): TradingHistoryWatermarks {
        if (!forbidScans) return super<TradingHistoryStore>.recoveryWatermarks()
        val lastEngineSequences =
            completions.values
                .groupBy { it.admission.candidate.order.marketId }
                .mapValues { (_, values) -> values.maxOf { it.matchingResult.lastEngineSequence } }
        return TradingHistoryWatermarks(admissions.keys.maxOrNull() ?: 0L, lastEngineSequences)
    }

    override fun preparations() = scan(preparations.values)

    override fun reservations() = scan(reservations.values)

    override fun recoveryReservations(): Sequence<OrderReservation> {
        if (!forbidScans) return super<TradingHistoryStore>.recoveryReservations()
        return activeReservations.values.asSequence()
    }

    override fun recoveryBalances(): Sequence<Balance> {
        if (!forbidScans) return super<TradingHistoryStore>.recoveryBalances()
        return recoveryBalanceIndex.asSequence()
    }

    override fun transactions() = scan(transactions.values)

    private fun <T> scan(values: Collection<T>): Sequence<T> {
        check(!forbidScans) { "active checkpoint must not scan cold history" }
        return values.asSequence()
    }

    companion object {
        fun copyAdmission(record: AdmissionRecord): AdmissionRecord {
            val value = record.candidate
            return TradingHistoryValues.admissionRecord(
                record.sequence,
                TradingHistoryValues.admissionCandidate(
                    value.order,
                    value.market,
                    value.feePolicySnapshot,
                    value.previousBalance,
                    value.nextBalance,
                    value.reservation,
                    value.reserveTransaction,
                ),
            )
        }
    }
}
