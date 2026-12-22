package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.FundsOrderDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.FundsDispatchSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.orders.FundsOrderDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryEnvelope
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.market.MarketDefinition
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.policy.PolicyMemberChange
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTier
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.protocol.MarketMatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchRead
import com.exchange.core.trading.protocol.dispatch.FundsDispatchReadStatus
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.dispatch.MarketFundsDispatchLimits
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultAckStatus
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.Publication
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 네트워크 경계의 단위 검사다. 실제 복제·단편화 증거는 별도 6노드 검사에서 수집한다. */
class FundsOrderDeliveryAgentTest {
    @Test
    fun `건수 창만 1024건까지 늘리고 기본 창과 조회 바이트 상한은 유지한다`() {
        val defaults = FundsOrderDeliveryLimits()
        assertEquals(64, defaults.maxInFlightEntries)
        assertEquals(64, defaults.maxReadEntries)
        assertEquals(256L * 1_024, defaults.maxReadBytes)
        assertEquals(512L * 1_024, defaults.maxInFlightBytes)
        for (entries in listOf(129, 512, 1_024)) {
            assertEquals(entries, FundsOrderDeliveryLimits(maxInFlightEntries = entries).maxInFlightEntries)
        }
        assertFailsWith<IllegalArgumentException> { FundsOrderDeliveryLimits(maxInFlightEntries = 0) }
        assertFailsWith<IllegalArgumentException> { FundsOrderDeliveryLimits(maxInFlightEntries = 1_025) }
        assertFailsWith<IllegalArgumentException> { FundsOrderDeliveryLimits(maxReadEntries = 257) }
        assertFailsWith<IllegalArgumentException> { FundsOrderDeliveryLimits(maxReadBytes = 256L * 1_024 + 1) }
        assertFailsWith<IllegalArgumentException> { FundsOrderDeliveryLimits(maxInFlightBytes = 512L * 1_024 + 1) }
    }

    @Test
    fun `묶음 전송을 켜도 한 건을 읽은 즉시 같은 시각에 매칭으로 보낸다`() {
        val f = Fixture(batchEnabled = true, compactLimit = true)
        f.publishInitialPolicy()
        f.admit(1, revision = 1)
        f.agent.use {
            val start = f.now
            repeat(10) { if (f.source.queries.isEmpty()) f.agent.doWork() }
            assertEquals(listOf(1L), f.source.queries)
            f.agent.doWork()
            val frame = f.transport.applies.single()
            val input = assertIs<SplitOrderDeliveryCommand.Apply>(frame.command).input
            assertEquals(1L, input.dispatchSequence)
            assertEquals(1L, input.context.stamp?.policyVersion)
            assertEquals(start, f.now)
        }
    }

    @Test
    fun `전송 대기 중 등급과 요율이 바뀌어도 같은 가격의 체결 순서와 주문별 수수료를 유지한다`() {
        val f = Fixture(batchEnabled = true, compactLimit = true)
        val seller = UserId("seller")
        val base = f.market.baseAssetId
        f.funds.prepareDevelopmentBalance(OpeningBalance("seller-opening", seller, base, Amount(10)), Instant.EPOCH)
        f.funds.rotateEpoch(seller, 0, 0)
        val initial = f.publishInitialPolicy()
        repeat(8) { f.admit(1, 50, revision = 1) }
        f.changeBuyerTier(initial)
        repeat(2) { f.admit(1, 50, revision = 2) }
        val sell =
            OrderIntent(
                f.market.marketId,
                7,
                Side.SELL,
                OrderType.LIMIT,
                TimeInForce.GTC,
                Price(50),
                Quantity(10),
                expectedMarketRevision = 2,
                expectedMemberRevision = 0,
            )
        val accepted = f.funds.admit(RequestToken(seller, 0, 1, 1), sell, Instant.EPOCH)
        assertEquals(AdmissionCode.ACCEPTED, assertIs<AdmissionReply.Recorded>(accepted).receipt.code)
        val expected = f.pending().entries
        assertEquals(List(8) { 1L } + List(3) { 2L }, expected.map { it.context.stamp?.policyVersion })
        assertEquals(List(8) { "NORMAL" } + listOf("PARTNER", "PARTNER", "NORMAL"), expected.map { it.context.stamp?.tierId })
        f.agent.use {
            f.cycles(20)
            assertNull(f.agent.failure)
            val batches = f.transport.applies.map { assertIs<SplitOrderDeliveryCommand.ApplyBatch>(it.command).inputs }
            assertEquals(listOf(8, 3), batches.map { it.size })
            assertEquals(expected, batches.flatten())
        }
        val stream = f.config.matchingConfiguration.resultStream(f.market.marketId)
        val results = f.matching.readResults(stream, 1, 64, 1_048_576).entries
        assertEquals(expected, results.map { it.input })
        val trades = results.last().events.filterIsInstance<TradeExecuted>()
        assertEquals(expected.take(10).map { it.order.orderId }, trades.map { it.makerOrderId })
        val calculator = f.config.settlementCalculator()
        val settled = f.funds.applyMatchingResultBatch(results, Instant.EPOCH, calculator, 100)
        assertEquals(FundsResultStatus.APPLIED, settled.status)
        assertEquals(FundsResultStatus.DUPLICATE, f.funds.applyMatchingResult(results.last(), Instant.EPOCH, calculator, 101).status)
        assertEquals(Balance(f.user, f.quote, Amount(498), Amount.ZERO), f.funds.currentBalance(f.user, f.quote))
        assertEquals(Balance(seller, f.quote, Amount(480), Amount.ZERO), f.funds.currentBalance(seller, f.quote))
        val recovery = f.funds.fundsRecoveryState()
        assertEquals(BigInteger.valueOf(22), recovery.financial.feeRevenueByAsset[f.quote])
    }

    @Test
    fun `64건 배치 여덟 개로 512건 창을 채우고 ACK64가 연 건수만 보내며 자금 기록 뒤에만 원본을 회수한다`() {
        val f =
            Fixture(
                limits = FundsOrderDeliveryLimits(maxInFlightEntries = 512),
                resultEntries = 513,
                batchEnabled = true,
                dispatchBytes = 1_024L * 1_024,
            )
        repeat(513) { f.admit(1, price = 1) }
        f.transport.holdMatching = true
        f.agent.use {
            f.cycles(20)
            val batches = f.transport.applies.map { assertIs<SplitOrderDeliveryCommand.ApplyBatch>(it.command).inputs }
            assertEquals(List(8) { 64 }, batches.map { it.size })
            assertEquals((1L..512L).toList(), batches.flatten().map { it.dispatchSequence })
            assertEquals((1L..449L step 64).toList(), f.source.queries)
            assertEquals(List(8) { 64 }, f.source.queryEntryLimits)
            assertEquals(512, f.matching.recoveryState().resultEntries)
            assertEquals(
                513,
                f.funds
                    .fundsRecoveryState()
                    .dispatch.dispatchEntries,
            )
            assertEquals(0L, f.pending().matchingAppliedThrough)
            assertTrue(f.transport.recordedAcks.isEmpty())
            val frameBytes =
                f.transport.applies.map {
                    f.transport.codec
                        .encode(it.correlationId, it.command)
                        .size
                }
            assertTrue(frameBytes.all { it <= SplitOrderDeliveryCodec.MAX_MESSAGE_BYTES })
            assertTrue(frameBytes.sum() <= f.config.deliveryLimits.maxInFlightBytes)

            // 매칭 ACK는 전송 credit을 돌려주지만 자금 ingress가 막혀 있으면 원본은 남는다.
            val matchingConnection = f.transport.connections.single { it.role == TradingServiceRole.MATCHING }
            val firstAck = matchingConnection.held.removeAt(0)
            assertEquals(64L, assertNotNull(firstAck.ack).through)
            f.transport.sourceAckOfferResult = Publication.BACK_PRESSURED
            matchingConnection.ready += firstAck
            f.cycles(4)
            val lastInput =
                assertIs<SplitOrderDeliveryCommand.Apply>(
                    f.transport.applies
                        .last()
                        .command,
                ).input
            assertEquals(513L, lastInput.dispatchSequence)
            assertEquals(9, f.transport.applies.size)
            assertTrue(513L in f.source.queries)
            assertTrue(f.source.queryEntryLimits.all { it == 64 })
            assertEquals(513, f.matching.recoveryState().resultEntries)
            assertEquals(
                513,
                f.funds
                    .fundsRecoveryState()
                    .dispatch.dispatchEntries,
            )
            assertEquals(0L, f.pending().matchingAppliedThrough)
            assertEquals(
                1L,
                f
                    .pending()
                    .entries
                    .first()
                    .dispatchSequence,
            )
            assertTrue(f.transport.recordedAcks.isEmpty())

            f.transport.sourceAckOfferResult = null
            f.cycles(2)
            assertEquals(listOf(64L), f.transport.recordedAcks.map { it.through })
            assertEquals(64L, f.pending().matchingAppliedThrough)
            assertEquals(
                65L,
                f
                    .pending()
                    .entries
                    .first()
                    .dispatchSequence,
            )
            assertEquals(
                449,
                f.funds
                    .fundsRecoveryState()
                    .dispatch.dispatchEntries,
            )

            f.transport.releaseMatching(onlyLast = true)
            f.cycles(4)
            assertEquals(listOf(64L, 513L), f.transport.recordedAcks.map { it.through })
            assertEquals(513L, f.pending().matchingAppliedThrough)
            assertEquals(
                0,
                f.funds
                    .fundsRecoveryState()
                    .dispatch.dispatchEntries,
            )
            assertTrue(f.pending().entries.isEmpty())
            assertEquals(513, f.matching.recoveryState().resultEntries)
            assertEquals(513, f.matching.restingOrders(f.market.marketId).size)
            assertEquals(Balance(f.user, f.quote, Amount(487), Amount(513)), f.funds.currentBalance(f.user, f.quote))

            matchingConnection.ready += firstAck
            f.cycles(2)
            assertEquals(9, f.transport.applies.size)
            assertEquals(listOf(64L, 513L), f.transport.recordedAcks.map { it.through })
            assertEquals(513, f.matching.recoveryState().resultEntries)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `묶음 응답을 잃어도 같은 연속 주문을 재전송하고 전체 확인만 자금에 기록한다`() {
        val f = Fixture(batchEnabled = true)
        repeat(3) { f.admit(1) }
        f.transport.holdMatching = true
        f.agent.use {
            f.cycles(8)
            val firstFrame =
                assertIs<SplitOrderDeliveryCommand.ApplyBatch>(
                    f.transport.applies
                        .single()
                        .command,
                )
            assertEquals(listOf(1L, 2L, 3L), firstFrame.inputs.map { it.dispatchSequence })
            assertEquals(3, f.matching.recoveryState().resultEntries)
            assertEquals(3, f.pending().entries.size)
            assertTrue(f.transport.recordedAcks.isEmpty())

            f.advance(f.config.deliveryLimits.attemptTimeoutNs + 1)
            f.cycles(1)
            f.transport.holdMatching = false
            f.advance(f.config.deliveryLimits.reconnectDelayNs + 1)
            f.cycles(12)

            assertEquals(listOf(firstFrame, firstFrame), f.transport.applies.map { it.command })
            assertEquals(listOf(3L), f.transport.recordedAcks.map { it.through })
            assertEquals(0, f.pending().entries.size)
            assertEquals(3, f.matching.recoveryState().resultEntries)
            assertEquals(Balance(f.user, f.quote, Amount(700), Amount(300)), f.funds.currentBalance(f.user, f.quote))
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `묶음 중 두 번째 주문이 BUSY면 첫 주문만 회수하고 미적용 순번부터 다시 보낸다`() {
        val f = Fixture(limits = FundsOrderDeliveryLimits(maxInFlightEntries = 512), resultEntries = 1, batchEnabled = true)
        repeat(3) { f.admit(1) }
        f.agent.use {
            f.cycles(12)
            val firstFrame =
                assertIs<SplitOrderDeliveryCommand.ApplyBatch>(
                    f.transport.applies
                        .single()
                        .command,
                )
            assertEquals(listOf(1L, 2L, 3L), firstFrame.inputs.map { it.dispatchSequence })
            assertEquals(listOf(1L), f.transport.recordedAcks.map { it.through })
            assertEquals(listOf(2L, 3L), f.pending().entries.map { it.dispatchSequence })
            assertEquals(1, f.matching.recoveryState().resultEntries)

            val resultStream = f.config.matchingConfiguration.resultStream(f.market.marketId)
            val settled = f.matching.acknowledgeFundsSettled(MatchingFundsSettledAck(resultStream, 1, f.context))
            assertEquals(MatchingResultAckStatus.ACKNOWLEDGED, settled.status)
            f.advance(f.config.deliveryLimits.busyMaxDelayNs + 1)
            f.cycles(12)

            val retried = assertIs<SplitOrderDeliveryCommand.Apply>(f.transport.applies[1].command)
            assertEquals(firstFrame.inputs[1], retried.input)
            assertEquals(listOf(1L, 2L), f.transport.recordedAcks.map { it.through })
            assertEquals(listOf(3L), f.pending().entries.map { it.dispatchSequence })
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `매칭 활성 상한의 최종 미실행도 전달 자료만 회수하고 두 예약을 남긴다`() {
        val f = Fixture(activeOrders = 1)
        f.admit(6)
        f.admit(2)
        f.agent.use {
            f.cycles(30)
            assertEquals(1, f.matching.restingOrders(f.market.marketId).size)
            assertEquals(1L, f.matching.lastEngineSequence(f.market.marketId))
            assertEquals(2, f.matching.recoveryState().resultEntries)
            assertEquals(2L, f.pending().matchingAppliedThrough)
            assertTrue(f.pending().entries.isEmpty())
            assertEquals(Balance(f.user, f.quote, Amount(200), Amount(800)), f.funds.currentBalance(f.user, f.quote))
            assertEquals(
                2,
                f.funds
                    .fundsRecoveryState()
                    .dispatch.activeOrders,
            )
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `음수 nanoTime 원점에서도 첫 연결과 주문 전달을 시작한다`() {
        val f = Fixture()
        f.now = -1_000_000_000_000L
        f.admit(6)
        f.agent.use {
            f.cycles(30)
            assertEquals(1L, f.pending().matchingAppliedThrough)
            assertEquals(1, f.matching.recoveryState().resultEntries)
            assertEquals(Balance(f.user, f.quote, Amount(400), Amount(600)), f.funds.currentBalance(f.user, f.quote))
        }
    }

    @Test
    fun `상대 조회 응답에서 재연결하면 닫힌 연결에 keepalive를 보내지 않는다`() {
        val f = Fixture()
        f.now = f.config.deliveryLimits.keepAliveNs + 1
        f.transport.describeLifecycle = "UNINITIALIZED"
        f.agent.use {
            f.cycles(1)
            f.advance(f.config.deliveryLimits.keepAliveNs + 1)
            f.cycles(5)
            assertTrue(f.transport.connections.isNotEmpty())
            assertTrue(f.transport.connections.all { it.closed })
            assertEquals(0, f.transport.closedKeepAliveCalls)
            f.transport.describeLifecycle = "RUNNING"
            f.advance(f.config.deliveryLimits.reconnectDelayNs + 1)
            f.admit(6)
            f.cycles(30)
            assertEquals(1L, f.pending().matchingAppliedThrough)
            assertEquals(0, f.transport.closedKeepAliveCalls)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `고정 설정과 다른 전송 한도는 연결을 열기 전에 거절한다`() {
        val f = Fixture()
        f.agent.use {
            assertFailsWith<IllegalArgumentException> {
                FundsOrderDeliveryAgent(
                    f.config,
                    f.source,
                    SplitOrderDeliveryEndpoint("/unused-driver", "0=funds:2000", "localhost:2007", 198),
                    SplitOrderDeliveryEndpoint("/unused-driver", "0=matching:3000", "localhost:3007", 199),
                    limits = f.config.deliveryLimits.copy(maxReadEntries = 1),
                    connectionFactory = f.transport,
                )
            }
            assertTrue(f.transport.connections.isEmpty())
            assertTrue(f.source.queries.isEmpty())
        }
    }

    @Test
    fun `ACK1을 받기 전에 두 번째 입력을 보내고 누적 ACK2만 자금 ingress에 기록한다`() {
        val f = Fixture()
        f.admit(6)
        f.admit(2)
        f.transport.holdMatching = true
        f.agent.use { agent ->
            f.cycles(8)
            assertEquals(listOf(1L, 2L), f.transport.applies.map { (it.command as SplitOrderDeliveryCommand.Apply).input.dispatchSequence })
            assertEquals(2, f.matching.recoveryState().resultEntries)
            assertEquals(2, f.pending().entries.size)
            assertTrue(f.transport.recordedAcks.isEmpty())

            // ACK1 유실도 ACK2의 연속 prefix로 확인할 수 있다.
            f.transport.releaseMatching(onlyLast = true)
            f.cycles(10)
            assertEquals(listOf(2L), f.transport.recordedAcks.map { it.through })
            assertEquals(0, f.pending().entries.size)
            assertEquals(2, f.matching.recoveryState().resultEntries)
            assertEquals(Balance(f.user, f.quote, Amount(200), Amount(800)), f.funds.currentBalance(f.user, f.quote))
            val firstAttempt = f.transport.applies.first()
            val input = (firstAttempt.command as SplitOrderDeliveryCommand.Apply).input
            f.transport.connections
                .last { it.role == TradingServiceRole.MATCHING }
                .ready +=
                f.transport.reply(
                    firstAttempt,
                    TradingServiceRole.MATCHING,
                    "APPLIED",
                    FundsMatchingAppliedAck(input.stream, 1, input.context),
                )
            f.cycles(3)
            assertEquals(2L, f.pending().matchingAppliedThrough)
            assertEquals(listOf(2L), f.transport.recordedAcks.map { it.through })
            assertNull(agent.failure)
        }
    }

    @Test
    fun `매칭 응답 유실은 같은 승인 원본 재전송으로 복구하고 예약과 결과를 반복하지 않는다`() {
        val f = Fixture()
        f.admit(6)
        f.transport.holdMatching = true
        f.agent.use {
            f.cycles(8)
            val first =
                (
                    f.transport.applies
                        .single()
                        .command as SplitOrderDeliveryCommand.Apply
                ).input
            f.advance(f.config.deliveryLimits.attemptTimeoutNs + 1)
            f.cycles(1)
            assertTrue(f.transport.connections.all { it.closed })
            f.transport.holdMatching = false
            f.advance(f.config.deliveryLimits.reconnectDelayNs + 1)
            f.cycles(12)
            val repeated =
                (
                    f.transport.applies
                        .last()
                        .command as SplitOrderDeliveryCommand.Apply
                ).input
            assertEquals(first, repeated)
            assertEquals(1, f.matching.recoveryState().resultEntries)
            assertEquals(1L, f.pending().matchingAppliedThrough)
            assertEquals(Balance(f.user, f.quote, Amount(400), Amount(600)), f.funds.currentBalance(f.user, f.quote))
        }
    }

    @Test
    fun `자금 ACK 응답 유실 뒤에는 확정 prefix를 다시 읽고 회수한 payload를 되살리지 않는다`() {
        val f = Fixture()
        f.admit(6)
        f.transport.dropSourceReplies = true
        f.agent.use {
            f.cycles(8)
            assertEquals(1L, f.pending().matchingAppliedThrough)
            assertEquals(0, f.pending().entries.size)
            f.advance(f.config.deliveryLimits.attemptTimeoutNs + 1)
            f.cycles(1)
            f.transport.dropSourceReplies = false
            f.advance(f.config.deliveryLimits.reconnectDelayNs + 1)
            f.cycles(14)
            assertEquals(1, f.transport.applies.size)
            assertTrue(f.source.queries.count { it == 1L } >= 2)
            assertEquals(1, f.matching.recoveryState().resultEntries)
            assertEquals(Balance(f.user, f.quote, Amount(400), Amount(600)), f.funds.currentBalance(f.user, f.quote))
        }
    }

    @Test
    fun `backpressure 중에도 두 egress와 keepalive를 poll하고 건수 창을 넘지 않는다`() {
        val limits = FundsOrderDeliveryLimits(maxInFlightEntries = 2)
        val f = Fixture(limits = limits)
        repeat(5) { f.admit(1, price = 1) }
        f.transport.holdMatching = true
        f.agent.use {
            f.cycles(10)
            assertEquals(2, f.transport.applies.size)
            f.transport.applyOfferResult = Publication.BACK_PRESSURED
            f.transport.releaseMatching()
            f.advance(limits.keepAliveNs + 1)
            f.cycles(1)
            f.advance(limits.ackDelayNs + 1)
            f.cycles(8)
            assertTrue(f.transport.connections.all { it.polls > 0 && it.keepAlives > 0 })
            assertEquals(2, f.transport.applies.size)
            assertEquals(3, f.pending().entries.size)
            f.transport.applyOfferResult = null
            f.transport.holdMatching = false
            f.cycles(15)
            assertEquals(5, f.matching.recoveryState().resultEntries)
            assertEquals(5L, f.pending().matchingAppliedThrough)
            assertEquals(0, f.pending().entries.size)
        }
    }

    @Test
    fun `실제 encoded bytes 창이 건수 창보다 먼저 가득 차면 다음 입력을 보관한다`() {
        val f =
            Fixture(
                limits = FundsOrderDeliveryLimits(maxInFlightEntries = 512, maxInFlightBytes = 32_768),
                userName = "😀".repeat(64),
            )
        repeat(512) { f.admit(1, price = 1) }
        f.transport.holdMatching = true
        f.agent.use {
            f.cycles(10)
            val bytes =
                f.transport.applies.sumOf {
                    f.transport.codec
                        .encode(it.correlationId, it.command)
                        .size
                }
            assertTrue(f.transport.applies.size in 1..63)
            assertTrue(bytes <= 32_768)
            assertEquals(64, f.pending().entries.size)
            assertEquals(
                512,
                f.funds
                    .fundsRecoveryState()
                    .dispatch.dispatchEntries,
            )
            assertEquals(0L, f.pending().matchingAppliedThrough)
        }
    }

    @Test
    fun `NOT_CONNECTED는 연결을 다시 열고 같은 원본을 사용한다`() {
        val f = Fixture()
        f.admit(6)
        f.transport.applyOfferResult = Publication.NOT_CONNECTED
        f.agent.use {
            f.cycles(8)
            assertTrue(f.transport.applies.isEmpty())
            assertTrue(f.transport.connections.all { it.closed })
            f.transport.applyOfferResult = null
            f.advance(f.config.deliveryLimits.reconnectDelayNs + 1)
            f.cycles(15)
            assertEquals(1, f.transport.applies.size)
            assertEquals(1L, f.pending().matchingAppliedThrough)
            assertEquals(Balance(f.user, f.quote, Amount(400), Amount(600)), f.funds.currentBalance(f.user, f.quote))
        }
    }

    @Test
    fun `팔로워와 재생 중에는 연결하지 않고 세대가 바뀐 뒤 늦은 조회를 버린다`() {
        val f = Fixture()
        f.admit(6)
        f.source.generation = null
        f.source.defer = true
        f.agent.use {
            f.cycles(4)
            assertTrue(f.transport.connections.isEmpty())
            f.source.generation = 1
            f.cycles(6)
            val previous = assertNotNull(f.source.deferred)
            f.source.generation = null
            f.cycles(1)
            assertTrue(previous.isCancelled)
            previous.complete(f.pending())
            f.cycles(2)
            assertTrue(f.transport.applies.isEmpty())
            f.source.generation = 2
            f.cycles(6)
            assertTrue(f.transport.applies.isEmpty())
            assertNotNull(f.source.deferred).complete(f.pending())
            f.cycles(8)
            assertEquals(1, f.transport.applies.size)
            assertEquals(1L, f.pending().matchingAppliedThrough)
        }
    }

    @Test
    fun `BUSY는 뒤쪽 pipeline 응답을 버리고 자금 payload와 예약을 유지한다`() {
        val f = Fixture(resultEntries = 1)
        f.admit(6)
        f.admit(2)
        f.agent.use {
            f.cycles(12)
            assertEquals(1, f.matching.recoveryState().resultEntries)
            assertEquals(Balance(f.user, f.quote, Amount(200), Amount(800)), f.funds.currentBalance(f.user, f.quote))
            assertEquals(1L, f.pending().matchingAppliedThrough)
            // 앞선 ACK1은 확정하고, BUSY인 두 번째 원본만 backoff 뒤 다시 보낸다.
            f.advance(f.config.deliveryLimits.busyMaxDelayNs + 1)
            f.cycles(12)
            assertTrue(f.pending().entries.any { it.dispatchSequence == 2L })
            assertTrue(f.transport.recordedAcks.none { it.through >= 2 })
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `GAP 뒤 이전 pipeline의 성공 응답으로 원본을 회수하지 않는다`() {
        val f = Fixture(limits = FundsOrderDeliveryLimits(maxInFlightEntries = 512))
        f.admit(6)
        f.admit(2)
        var inject = true
        f.transport.overrideMatching = { envelope ->
            if (inject) {
                val input = (envelope.command as SplitOrderDeliveryCommand.Apply).input
                if (input.dispatchSequence == 1L) {
                    f.transport.reply(envelope, TradingServiceRole.MATCHING, "GAP", expected = 1)
                } else {
                    inject = false
                    f.transport.reply(
                        envelope,
                        TradingServiceRole.MATCHING,
                        "APPLIED",
                        FundsMatchingAppliedAck(input.stream, 2, input.context),
                    )
                }
            } else {
                null
            }
        }
        f.agent.use {
            f.cycles(5)
            assertEquals(2, f.pending().entries.size)
            assertTrue(f.transport.recordedAcks.isEmpty())
            f.cycles(12)
            assertEquals(2, f.matching.recoveryState().resultEntries)
            assertEquals(2L, f.pending().matchingAppliedThrough)
        }
    }

    @Test
    fun `source에서 이미 회수한 GAP 위치는 복구 불일치로 드러내고 건너뛰지 않는다`() {
        val f = Fixture()
        f.admit(6)
        f.admit(2)
        val first = f.pending().entries.first()
        f.funds.acknowledgeMatchingApplied(FundsMatchingAppliedAck(first.stream, 1, first.context))
        f.transport.overrideMatching = { envelope -> f.transport.reply(envelope, TradingServiceRole.MATCHING, "GAP", expected = 1) }
        f.agent.use {
            f.cycles(12)
            assertNotNull(f.agent.failure)
            assertTrue(
                f.agent.diagnostic
                    .orEmpty()
                    .contains("durable source prefix"),
            )
            assertEquals(1L, f.pending().matchingAppliedThrough)
            assertTrue(f.transport.recordedAcks.isEmpty())
        }
    }

    @Test
    fun `작은 조회 예산은 requiredBytes 오류로 보이고 무한 빈 batch로 재시도하지 않는다`() {
        val f = Fixture()
        f.admit(6)
        f.source.overrideRead = {
            FundsDispatchRead(
                FundsDispatchReadStatus.BATCH_TOO_SMALL,
                issued = 1,
                requiredBytes = f.config.deliveryLimits.maxReadBytes + 1,
                nextSequence = 1,
            )
        }
        f.agent.use {
            f.cycles(12)
            assertNotNull(f.agent.failure)
            assertTrue(
                f.agent.diagnostic
                    .orEmpty()
                    .contains("requiredBytes="),
            )
            assertEquals(1, f.source.queries.size)
            assertTrue(f.transport.applies.isEmpty())
            assertEquals(1, f.pending().entries.size)
        }
    }

    @Test
    fun `미래 ACK와 순번 고갈은 성공 환류 없이 해당 stream을 중단한다`() {
        for (code in listOf("APPLIED", "SEQUENCE_EXHAUSTED")) {
            val f = Fixture()
            f.admit(6)
            f.transport.overrideMatching = { envelope ->
                val input = (envelope.command as SplitOrderDeliveryCommand.Apply).input
                f.transport.reply(
                    envelope,
                    TradingServiceRole.MATCHING,
                    code,
                    if (code == "APPLIED") FundsMatchingAppliedAck(input.stream, 2, input.context) else null,
                )
            }
            f.agent.use {
                f.cycles(12)
                assertNotNull(f.agent.failure)
                assertTrue(f.transport.recordedAcks.isEmpty())
                assertEquals(1, f.pending().entries.size)
                assertEquals(1, f.transport.applies.size)
            }
        }
    }

    @Test
    fun `Long 마지막 순번 뒤에는 null cursor를 유지하고 음수나 영으로 wrap하지 않는다`() {
        val f = Fixture()
        f.admit(6)
        val finalInput =
            f
                .pending()
                .entries
                .single()
                .copy(dispatchSequence = Long.MAX_VALUE)
        f.source.overrideRead = { from ->
            if (from == 1L) {
                FundsDispatchRead(
                    FundsDispatchReadStatus.PRUNED,
                    matchingAppliedThrough = Long.MAX_VALUE - 1,
                    issued = Long.MAX_VALUE,
                    nextSequence = Long.MAX_VALUE,
                )
            } else {
                FundsDispatchRead(
                    FundsDispatchReadStatus.BATCH,
                    listOf(finalInput),
                    matchingAppliedThrough = Long.MAX_VALUE - 1,
                    issued = Long.MAX_VALUE,
                    nextSequence = null,
                )
            }
        }
        f.transport.overrideMatching = { envelope ->
            f.transport.reply(
                envelope,
                TradingServiceRole.MATCHING,
                "APPLIED",
                FundsMatchingAppliedAck(finalInput.stream, Long.MAX_VALUE, finalInput.context),
            )
        }
        f.transport.overrideSourceAck = { envelope ->
            f.transport.reply(
                envelope,
                TradingServiceRole.FUNDS,
                "ACKNOWLEDGED",
                FundsMatchingAppliedAck(finalInput.stream, Long.MAX_VALUE, finalInput.context),
            )
        }
        f.agent.use {
            f.cycles(20)
            assertEquals(listOf(1L, Long.MAX_VALUE), f.source.queries)
            assertEquals(listOf(Long.MAX_VALUE), f.transport.recordedAcks.map { it.through })
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `다른 honest peer의 지문은 source 회수 전에 거절한다`() {
        val f = Fixture()
        f.admit(6)
        f.transport.wrongTopology = true
        f.agent.use {
            assertFailsWith<IllegalArgumentException> { f.cycles(5) }
            assertTrue(f.transport.applies.isEmpty())
            assertTrue(f.transport.recordedAcks.isEmpty())
            assertEquals(1, f.pending().entries.size)
        }
        assertTrue(f.transport.connections.all { it.closed })
    }

    @Test
    fun `연결 생성 offer poll keepalive close는 전송 스레드 하나가 소유하고 종료한다`() {
        val f = Fixture()
        f.admit(6)
        f.agent.start()
        try {
            assertTrue(f.transport.offeredApply.await(3, TimeUnit.SECONDS))
        } finally {
            f.agent.close()
        }
        assertEquals(1, f.transport.ownerThreads.size)
        val owner = f.transport.ownerThreads.single()
        assertEquals("funds-order-delivery", owner.name)
        assertFalse(owner.isAlive)
        assertTrue(f.transport.connections.all { it.closed })
        assertNull(f.agent.failure)
    }

    @Test
    fun `자금으로 보낼 ACK가 막혀도 전송 한도 두 건 중 한 자리는 주문에 쓰고 원본은 보존한다`() {
        val limits = FundsOrderDeliveryLimits(maxInFlightEntries = 2)
        val f = Fixture(limits = limits)
        f.transport.sourceAckOfferResult = Publication.BACK_PRESSURED
        f.agent.use {
            f.admit(1)
            f.cycles(10)
            f.advance(limits.ackDelayNs + limits.busyMinDelayNs + 1)
            f.transport.holdMatching = true
            repeat(2) { f.admit(1) }
            f.cycles(10)

            assertEquals(2, f.transport.applies.size)
            assertTrue(f.transport.recordedAcks.isEmpty())
            assertEquals(0L, f.pending().matchingAppliedThrough)
            assertEquals(3, f.pending().entries.size)

            f.transport.sourceAckOfferResult = null
            f.cycles(5)
            assertEquals(listOf(1L), f.transport.recordedAcks.map { it.through })
            assertEquals(3, f.transport.applies.size)
            assertEquals(2, f.pending().entries.size)

            f.transport.holdMatching = false
            f.transport.releaseMatching()
            f.cycles(10)
            assertEquals(3L, f.pending().matchingAppliedThrough)
            assertTrue(f.pending().entries.isEmpty())
            assertEquals(3, f.transport.applies.size)
        }
    }

    private class Fixture(
        limits: FundsOrderDeliveryLimits = FundsOrderDeliveryLimits(),
        resultEntries: Int = 100,
        activeOrders: Int = 8_192,
        userName: String = "buyer",
        batchEnabled: Boolean = false,
        compactLimit: Boolean = false,
        dispatchBytes: Long = 65_536,
    ) {
        val quote = AssetId("QUOTE")
        val user = UserId(userName)
        val market = MarketDefinition(MarketId("A-QUOTE"), AssetId("A"), quote, 0)
        val context =
            TradingMarketContext(
                market,
                TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)),
                0,
            )
        private val manifest =
            TradingClusterManifest(
                ClusterLineage(1, 2),
                "worker-unit",
                "0".repeat(64),
                "1".repeat(64),
                7,
                listOf(context),
                TradingResourceLimits(),
                configuredAssetScales = if (compactLimit) mapOf(quote to 0) else emptyMap(),
            )
        private val topology = TradingRoleTopology(manifest, listOf(TradingMarketAssignment(market.marketId, ClusterLineage(3, 4), 1)))
        private val fundsDeclaration =
            TradingRoleDeclaration(
                TradingServiceRole.FUNDS,
                manifest.lineage,
                7,
                listOf(context),
                mapOf(market.marketId to 1L),
            )
        private val matchingDeclaration =
            TradingRoleDeclaration(
                TradingServiceRole.MATCHING,
                ClusterLineage(3, 4),
                7,
                listOf(context),
                mapOf(market.marketId to 1L),
            )
        val config =
            SplitTradingConfiguration(
                topology,
                fundsDeclaration,
                matchingDeclaration,
                dispatchLimits =
                    if (batchEnabled) {
                        FundsDispatchLimits(
                            mapOf(
                                market.marketId to
                                    MarketFundsDispatchLimits(maxDispatchBytes = dispatchBytes, maxActiveBytes = dispatchBytes),
                            ),
                            maxDispatchBytes = dispatchBytes,
                            maxActiveBytes = dispatchBytes,
                        )
                    } else {
                        FundsDispatchLimits.defaults(manifest)
                    },
                matchingLimits =
                    MatchingIntakeLimits(
                        mapOf(
                            market.marketId to MarketMatchingIntakeLimits(maxResultEntries = resultEntries, maxActiveOrders = activeOrders),
                        ),
                        maxResultEntries = resultEntries,
                        maxActiveOrders = activeOrders,
                    ),
                deliveryLimits = limits,
                inputContractVersion = if (batchEnabled) 2 else 1,
                transferBatchEnabled = batchEnabled,
                compactLimitDispatchEnabled = compactLimit,
            )
        val funds =
            config.funds().also {
                it.initialize(manifest)
                it.prepareDevelopmentBalance(OpeningBalance("unit-opening", user, quote, Amount(1_000)), Instant.EPOCH)
                it.rotateEpoch(user, 0, 0)
            }
        val matching = config.matching().also { it.initialize() }
        val stream = config.dispatchConfiguration.stream(market.marketId)
        val source = Source(this)
        val transport = Transport(this)
        var now = 1L
        private var nextToken = 1L
        val agent =
            FundsOrderDeliveryAgent(
                config,
                source,
                SplitOrderDeliveryEndpoint("/unused-driver", "0=funds:2000", "localhost:2007", 198),
                SplitOrderDeliveryEndpoint("/unused-driver", "0=matching:3000", "localhost:3007", 199),
                connectionFactory = transport,
                nanoTime = { now },
            )

        fun publishInitialPolicy(): TradingPolicyChange {
            val seed = PolicyTopology.seed(manifest, topology.assignments)
            val release = PolicyValidation.revise(seed, seed.copy(version = 1))
            val first = TradingPolicyChange("1:2", 1, "first", "", 7, 0, release)
            val replies = PolicyTransfer.transfer(first).mapIndexed { index, frame -> funds.policy(frame, 1L + index) }
            assertEquals(PolicyOutcome.APPLIED, replies.last().decision?.outcome)
            return first
        }

        fun changeBuyerTier(first: TradingPolicyChange) {
            val initial = requireNotNull(first.release)
            val rates =
                mapOf(
                    "NORMAL" to MakerTakerFeeRates(FeeRate(40_000), FeeRate(40_000)),
                    "PARTNER" to MakerTakerFeeRates(FeeRate(20_000), FeeRate(20_000)),
                )
            val revised =
                initial.copy(
                    version = 2,
                    parentVersion = 1,
                    tiers = initial.tiers + PolicyTier("PARTNER", "Partner", true),
                    markets = initial.markets.map { it.copy(scheduleVersion = 2, rates = rates) },
                )
            val change =
                TradingPolicyChange(
                    "1:2",
                    2,
                    "change",
                    PolicyTransfer.transfer(first).last().commandHash,
                    7,
                    1,
                    PolicyValidation.revise(initial, revised),
                    listOf(PolicyMemberChange(user, 0, "PARTNER")),
                )
            val replies = PolicyTransfer.transfer(change).mapIndexed { index, frame -> funds.policy(frame, 20L + index) }
            assertEquals(PolicyOutcome.APPLIED, replies.last().decision?.outcome)
        }

        fun admit(
            quantity: Long,
            price: Long = 100,
            revision: Long? = null,
        ) {
            val reply =
                funds.admit(
                    RequestToken(user, 0, 1, nextToken++),
                    OrderIntent(
                        market.marketId,
                        7,
                        Side.BUY,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        Price(price),
                        Quantity(quantity),
                        expectedMarketRevision = revision,
                        expectedMemberRevision = revision?.minus(1),
                    ),
                    Instant.EPOCH,
                )
            assertIs<AdmissionReply.Recorded>(reply, "fixture admission: $reply")
        }

        fun pending(): FundsDispatchRead {
            val first = funds.pendingDispatch(stream, 1, 64, 256L * 1_024)
            return if (first.status == FundsDispatchReadStatus.PRUNED && first.matchingAppliedThrough < Long.MAX_VALUE) {
                funds.pendingDispatch(stream, first.matchingAppliedThrough + 1, 64, 256L * 1_024)
            } else {
                first
            }
        }

        fun cycles(count: Int) {
            repeat(count) { agent.doWork() }
        }

        fun advance(ns: Long) {
            now += ns
        }
    }

    private class Source(
        val f: Fixture,
    ) : FundsDispatchSource {
        var generation: Long? = 1
        var defer = false
        var deferred: CompletableFuture<FundsDispatchRead>? = null
        var overrideRead: ((Long) -> FundsDispatchRead)? = null
        val queries = mutableListOf<Long>()
        val queryEntryLimits = mutableListOf<Int>()

        override fun activeGeneration() = generation

        override fun readDispatch(
            generation: Long,
            stream: FundsDispatchStream,
            fromSequence: Long,
            maxEntries: Int,
            maxBytes: Long,
        ): CompletableFuture<FundsDispatchRead> {
            queries += fromSequence
            queryEntryLimits += maxEntries
            assertEquals(this.generation, generation)
            if (defer) return CompletableFuture<FundsDispatchRead>().also { deferred = it }
            return CompletableFuture.completedFuture(
                overrideRead?.invoke(fromSequence) ?: f.funds.pendingDispatch(stream, fromSequence, maxEntries, maxBytes),
            )
        }
    }

    private class Transport(
        val f: Fixture,
    ) : SplitOrderDeliveryConnectionFactory {
        val codec = SplitOrderDeliveryCodec(f.config.inputContractVersion)
        val connections = mutableListOf<Connection>()
        val ownerThreads = ConcurrentHashMap.newKeySet<Thread>()
        val offeredApply = CountDownLatch(1)
        val applies = mutableListOf<SplitOrderDeliveryEnvelope>()
        val recordedAcks = mutableListOf<FundsMatchingAppliedAck>()
        var holdMatching = false
        var dropSourceReplies = false
        var wrongTopology = false
        var describeLifecycle = "RUNNING"
        var closedKeepAliveCalls = 0
        var applyOfferResult: Long? = null
        var sourceAckOfferResult: Long? = null
        var overrideMatching: ((SplitOrderDeliveryEnvelope) -> SplitOrderDeliveryReply?)? = null
        var overrideSourceAck: ((SplitOrderDeliveryEnvelope) -> SplitOrderDeliveryReply?)? = null

        override fun begin(
            endpoint: SplitOrderDeliveryEndpoint,
            timeoutNs: Long,
            onReply: (SplitOrderDeliveryReply) -> Unit,
        ): SplitOrderDeliveryConnectAttempt {
            ownerThreads += Thread.currentThread()
            val connection = Connection(if (endpoint.clusterId == 198) TradingServiceRole.FUNDS else TradingServiceRole.MATCHING, onReply)
            connections += connection
            return object : SplitOrderDeliveryConnectAttempt {
                override fun poll(): SplitOrderDeliveryConnection {
                    ownerThreads += Thread.currentThread()
                    return connection
                }

                override fun close() {
                    ownerThreads += Thread.currentThread()
                }
            }
        }

        fun reply(
            envelope: SplitOrderDeliveryEnvelope,
            role: TradingServiceRole,
            code: String,
            ack: FundsMatchingAppliedAck? = null,
            expected: Long? = null,
        ) = SplitOrderDeliveryReply(
            envelope.correlationId,
            code,
            role,
            if (role == TradingServiceRole.FUNDS) f.config.fundsLineage else f.config.matchingLineage,
            if (wrongTopology) "f".repeat(64) else f.config.topologySha256,
            1,
            ack,
            expected,
            lifecycle = if (code == "DESCRIBED") describeLifecycle else "RUNNING",
        )

        private fun applyBatch(
            envelope: SplitOrderDeliveryEnvelope,
            entries: List<FundsOrderDispatch>,
        ): SplitOrderDeliveryReply {
            var ack: FundsMatchingAppliedAck? = null
            var code = "APPLIED"
            for (input in entries) {
                val result = f.matching.apply(input)
                code = result.status.name
                when (code) {
                    "APPLIED", "DUPLICATE", "PRUNED" -> ack = result.ack
                    "BUSY" -> return reply(envelope, TradingServiceRole.MATCHING, code, ack, input.dispatchSequence)
                    else -> return reply(envelope, TradingServiceRole.MATCHING, code, expected = result.expectedSequence)
                }
            }
            return reply(envelope, TradingServiceRole.MATCHING, code, ack)
        }

        fun releaseMatching(onlyLast: Boolean = false) {
            connections.filter { it.role == TradingServiceRole.MATCHING && !it.closed }.forEach { connection ->
                if (onlyLast && connection.held.isNotEmpty()) {
                    connection.ready += connection.held.last()
                } else {
                    connection.ready.addAll(connection.held)
                }
                connection.held.clear()
            }
        }

        inner class Connection(
            val role: TradingServiceRole,
            val onReply: (SplitOrderDeliveryReply) -> Unit,
        ) : SplitOrderDeliveryConnection {
            var closed = false
            var polls = 0
            var keepAlives = 0
            val ready = ArrayDeque<SplitOrderDeliveryReply>()
            val held = mutableListOf<SplitOrderDeliveryReply>()
            override val isClosed get() = closed

            override fun offer(bytes: ByteArray): Long {
                ownerThreads += Thread.currentThread()
                check(!closed)
                val envelope = codec.decode(bytes)
                when (val command = envelope.command) {
                    SplitOrderDeliveryCommand.DescribePeer -> {
                        ready += reply(envelope, role, "DESCRIBED")
                    }

                    is SplitOrderDeliveryCommand.Apply -> {
                        applyOfferResult?.let { return it }
                        applies += envelope
                        offeredApply.countDown()
                        val response =
                            overrideMatching?.invoke(envelope) ?: f.matching.apply(command.input).let {
                                reply(envelope, role, it.status.name, it.ack, it.expectedSequence)
                            }
                        if (holdMatching) held += response else ready += response
                    }

                    is SplitOrderDeliveryCommand.ApplyBatch -> {
                        applyOfferResult?.let { return it }
                        applies += envelope
                        offeredApply.countDown()
                        val response = overrideMatching?.invoke(envelope) ?: applyBatch(envelope, command.inputs)
                        if (holdMatching) held += response else ready += response
                    }

                    is SplitOrderDeliveryCommand.RecordAck -> {
                        sourceAckOfferResult?.let { return it }
                        recordedAcks += command.ack
                        val response =
                            overrideSourceAck?.invoke(envelope) ?: f.funds.acknowledgeMatchingApplied(command.ack).let {
                                reply(envelope, role, it.status.name, command.ack.copy(through = it.matchingAppliedThrough))
                            }
                        if (!dropSourceReplies) ready += response
                    }

                    else -> {
                        error("unexpected worker command")
                    }
                }
                return 1
            }

            override fun poll(): Int {
                ownerThreads += Thread.currentThread()
                check(!closed)
                polls++
                val count = ready.size
                repeat(count) { onReply(ready.removeFirst()) }
                return count
            }

            override fun keepAlive(): Boolean {
                ownerThreads += Thread.currentThread()
                if (closed) closedKeepAliveCalls++
                check(!closed)
                keepAlives++
                return true
            }

            override fun close() {
                ownerThreads += Thread.currentThread()
                closed = true
            }
        }
    }
}
