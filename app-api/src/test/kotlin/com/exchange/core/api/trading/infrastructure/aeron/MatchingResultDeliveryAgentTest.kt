package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.configuration.MatchingResultDeliveryLimits
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.MatchingResultSource
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryEnvelope
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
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
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.funding.state.FundsResultStatus
import com.exchange.core.trading.protocol.MarketMatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.protocol.dispatch.MarketFundsDispatchLimits
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultRead
import com.exchange.core.trading.protocol.result.MatchingResultReadStatus
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.AdmissionReply
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.TradingLifecycle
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 작업의 제어·재전송 경계 검사다. 실제 Aeron·복제 로그 증거는 별도 6노드 검사에서 수집한다. */
class MatchingResultDeliveryAgentTest {
    @Test
    fun `64건 배치16개의 창은 1025번째 조회를 막고 ACK64 뒤에 다시 연다`() {
        val f =
            Fixture(
                limits = MatchingResultDeliveryLimits(maxReadEntries = 64, maxInFlightEntries = 1_024),
                batchEnabled = true,
                dispatchBytes = 1L * 1_024 * 1_024,
                buyerOpeningBalance = 2_048,
            )
        repeat(1_025) { f.produce() }
        f.transport.holdFunds = true
        f.agent.use {
            f.cycles(24)
            val batches = f.transport.applies.map { assertIs<SplitResultDeliveryCommand.ApplyBatch>(it.command).results }
            assertEquals(List(16) { 64 }, batches.map { it.size })
            assertEquals((1L..1_024L).toList(), batches.flatten().map { it.resultSequence })
            assertEquals(List(16) { it * 64L + 1 }, f.source.queries.map { it.from })
            assertEquals(1_025, f.matching.recoveryState().resultEntries)
            assertEquals(0L, f.confirmed())
            assertTrue(f.transport.recordedAcks.isEmpty())
            val frameBytes =
                f.transport.fundsConnection.offers.filter {
                    f.transport.codec
                        .decode(it)
                        .command is SplitResultDeliveryCommand.ApplyBatch
                }
            assertTrue(frameBytes.all { it.size <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES })
            assertTrue(frameBytes.sumOf { it.size } + f.config.resultDeliveryLimits.controlReserve(f.config) <= 4L * 1_024 * 1_024)

            val fundsConnection = f.transport.fundsConnection
            fundsConnection.ready += fundsConnection.held.removeAt(0)
            f.cycles(4)
            assertEquals(listOf(64L), f.transport.recordedAcks.map { it.through })
            assertEquals(64L, f.confirmed())
            assertEquals(961, f.matching.recoveryState().resultEntries)
            assertEquals(1_025L, f.source.queries[16].from)
            val next =
                assertIs<SplitResultDeliveryCommand.Apply>(
                    f.transport.applies
                        .last()
                        .command,
                )
            assertEquals(1_025L, next.result.resultSequence)
            assertEquals(17, f.transport.applies.size)

            f.transport.releaseFunds(onlyLast = true)
            f.cycles(8)
            assertEquals(listOf(64L, 1_025L), f.transport.recordedAcks.map { it.through })
            assertEquals(1_025L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertEquals(1_025, assertNotNull(f.funds.fundsRecoveryState().results).receipts.size)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `32건 GTC 형식은 같은 크기의 기존 프레임만 바꾸고 33건을 쪼개지 않는다`() {
        for (count in listOf(32, 33)) {
            val f =
                Fixture(
                    limits = MatchingResultDeliveryLimits(maxReadEntries = 96, maxInFlightEntries = 128),
                    batchEnabled = true,
                    sellerOpeningBalance = 64,
                    compactGtcResult32Enabled = true,
                )
            f.agent.use {
                f.produce(quantity = 64, side = Side.SELL)
                f.cycles(12)
                assertEquals(1L, f.confirmed())
                val expected = List(count) { f.produce() }
                f.advance(1_000_000)
                f.cycles(12)
                val batches =
                    f.transport.fundsConnection.offers.filter {
                        f.transport.codec
                            .decode(it)
                            .command is SplitResultDeliveryCommand.ApplyBatch
                    }
                val frame = batches.single()
                val flags =
                    ByteBuffer
                        .wrap(frame)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .getShort(6)
                        .toInt()
                if (count == 32) assertTrue(flags in 20..21) else assertEquals(0, flags)
                val command =
                    assertIs<SplitResultDeliveryCommand.ApplyBatch>(
                        f.transport.codec
                            .decode(frame)
                            .command,
                    )
                assertEquals(expected, command.results)
                assertEquals(count + 1L, f.confirmed())
                assertNull(f.agent.failure)
            }
        }
    }

    @Test
    fun `64건 배치 두 개를 응답 없이 보내고 마지막 누적 ACK로 128건만 회수한다`() {
        val f =
            Fixture(
                limits = MatchingResultDeliveryLimits(maxReadEntries = 64, maxInFlightEntries = 128),
                batchEnabled = true,
                dispatchBytes = 256L * 1_024,
            )
        repeat(129) { f.produce() }
        f.transport.holdFunds = true
        f.agent.use {
            f.cycles(12)
            val batches = f.transport.applies.map { assertIs<SplitResultDeliveryCommand.ApplyBatch>(it.command).results }
            assertEquals(listOf(64, 64), batches.map { it.size })
            assertEquals((1L..128L).toList(), batches.flatten().map { it.resultSequence })
            assertEquals(listOf(1L, 65L), f.source.queries.map { it.from })
            assertEquals(129, f.matching.recoveryState().resultEntries)
            assertEquals(0L, f.confirmed())
            assertTrue(f.transport.recordedAcks.isEmpty())
            val frameBytes =
                f.transport.applies.map {
                    f.transport.codec
                        .encode(it.correlationId, it.command)
                        .size
                }
            assertTrue(frameBytes.all { it <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES })
            assertTrue(frameBytes.sum() + f.config.resultDeliveryLimits.controlReserve(f.config) <= 4L * 1_024 * 1_024)

            f.transport.releaseFunds(onlyLast = true)
            f.transport.holdFunds = false
            f.cycles(12)
            assertEquals(listOf(128L, 129L), f.transport.recordedAcks.map { it.through })
            assertEquals(129L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertEquals(129, assertNotNull(f.funds.fundsRecoveryState().results).receipts.size)

            val previous = f.transport.applies.first()
            f.transport.fundsConnection.ready += f.transport.reply(previous, TradingServiceRole.FUNDS, "DUPLICATE", f.ack(64))
            f.cycles(2)
            assertEquals(listOf(128L, 129L), f.transport.recordedAcks.map { it.through })
            assertEquals(129L, f.confirmed())
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `64건 배치의 적용된 접두사만 회수하고 다음 순번부터 다시 보낸다`() {
        val f = Fixture(limits = MatchingResultDeliveryLimits(maxReadEntries = 64, maxInFlightEntries = 128), batchEnabled = true)
        val results = List(64) { f.produce() }
        f.transport.overrideFunds = { envelope ->
            val batch = assertIs<SplitResultDeliveryCommand.ApplyBatch>(envelope.command)
            assertEquals(results, batch.results)
            for (result in batch.results.take(33)) {
                val applied = f.funds.applyMatchingResult(result, Instant.EPOCH, f.config.settlementCalculator())
                assertEquals(FundsResultStatus.APPLIED, applied.status)
            }
            f.transport.reply(envelope, TradingServiceRole.FUNDS, "NOT_READY", f.ack(33), expected = 34)
        }
        f.agent.use {
            f.cycles(10)
            assertEquals(listOf(33L), f.transport.recordedAcks.map { it.through })
            assertEquals(33L, f.confirmed())
            assertEquals(31, f.matching.recoveryState().resultEntries)
            assertEquals(33, assertNotNull(f.funds.fundsRecoveryState().results).receipts.size)

            f.transport.overrideFunds = null
            f.advance(f.config.resultDeliveryLimits.busyMinDelayNs)
            f.cycles(12)
            val retry =
                assertIs<SplitResultDeliveryCommand.ApplyBatch>(
                    f.transport.applies
                        .last()
                        .command,
                )
            assertEquals(results.drop(33), retry.results)
            assertEquals(listOf(33L, 64L), f.transport.recordedAcks.map { it.through })
            assertEquals(64L, f.confirmed())
            assertEquals(64, assertNotNull(f.funds.fundsRecoveryState().results).receipts.size)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `큰 배치의 GAP은 앞 순번부터 재전송하고 미래 ACK를 만들지 않는다`() {
        val f = Fixture(limits = MatchingResultDeliveryLimits(maxReadEntries = 64, maxInFlightEntries = 128), batchEnabled = true)
        val results = List(64) { f.produce() }
        var rejected = false
        f.transport.overrideFunds = { envelope ->
            if (!rejected) {
                rejected = true
                f.transport.reply(envelope, TradingServiceRole.FUNDS, "GAP", expected = 1)
            } else {
                null
            }
        }
        f.agent.use {
            f.cycles(4)
            assertTrue(f.transport.recordedAcks.isEmpty())
            assertEquals(0L, f.confirmed())
            assertEquals(64, f.matching.recoveryState().resultEntries)
            f.cycles(12)
            val delivered = f.transport.applies.map { assertIs<SplitResultDeliveryCommand.ApplyBatch>(it.command).results }
            assertEquals(listOf(results, results), delivered)
            assertEquals(listOf(64L), f.transport.recordedAcks.map { it.through })
            assertEquals(64, assertNotNull(f.funds.fundsRecoveryState().results).receipts.size)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `부분 적용 ACK만 회수하고 막힌 순번부터 다시 보낸다`() {
        val f = Fixture(batchEnabled = true)
        val results = List(3) { f.produce() }
        f.transport.overrideFunds = { envelope ->
            val batch = assertIs<SplitResultDeliveryCommand.ApplyBatch>(envelope.command)
            assertEquals(results, batch.results)
            val applied = f.funds.applyMatchingResult(results.first(), Instant.EPOCH, f.config.settlementCalculator())
            assertEquals("APPLIED", applied.status.name)
            f.transport.reply(envelope, TradingServiceRole.FUNDS, "NOT_READY", applied.ack, expected = 2)
        }
        f.agent.use {
            f.cycles(10)
            assertEquals(1, f.transport.applies.size)
            assertEquals(listOf(1L), f.transport.recordedAcks.map { it.through })
            assertEquals(2, f.matching.recoveryState().resultEntries)
            assertEquals(1L, f.confirmed())

            f.transport.overrideFunds = null
            f.advance(f.config.resultDeliveryLimits.busyMinDelayNs)
            f.cycles(10)
            val retry =
                assertIs<SplitResultDeliveryCommand.ApplyBatch>(
                    f.transport.applies
                        .last()
                        .command,
                )
            assertEquals(results.drop(1), retry.results)
            assertEquals(listOf(1L, 3L), f.transport.recordedAcks.map { it.through })
            assertEquals(3L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `막힌 순번을 포함한 부분 ACK는 결과를 회수하지 않는다`() {
        val f = Fixture(batchEnabled = true)
        repeat(3) { f.produce() }
        f.transport.overrideFunds = { envelope ->
            f.transport.reply(envelope, TradingServiceRole.FUNDS, "NOT_READY", f.ack(2), expected = 2)
        }
        f.agent.use {
            f.cycles(12)
            assertNotNull(f.agent.failure)
            assertEquals(0L, f.confirmed())
            assertTrue(f.transport.recordedAcks.isEmpty())
            assertEquals(3, f.matching.recoveryState().resultEntries)
        }
    }

    @Test
    fun `대기 결과와 체결 결과를 정산하고 자기 로그 ACK 뒤에만 결과를 회수한다`() {
        val f = Fixture()
        f.produce(side = Side.SELL, price = 100)
        f.agent.use {
            f.cycles(15)
            assertEquals(Balance(f.seller, f.asset, Amount(4), Amount(1)), f.funds.currentBalance(f.seller, f.asset))
            assertEquals(1, f.matching.restingOrders(f.market.marketId).size)
            assertEquals(0, f.matching.recoveryState().resultEntries)
            f.produce(price = 100)
            // 빈 source 조회의 1ms 재조회 지연이 지난 뒤 새 결과를 읽는다.
            f.advance(f.config.resultDeliveryLimits.busyMinDelayNs)
            f.cycles(15)
            assertEquals(Balance(f.buyer, f.quote, Amount(900), Amount.ZERO), f.funds.currentBalance(f.buyer, f.quote))
            assertEquals(Balance(f.buyer, f.asset, Amount(1), Amount.ZERO), f.funds.currentBalance(f.buyer, f.asset))
            assertEquals(Balance(f.seller, f.quote, Amount(100), Amount.ZERO), f.funds.currentBalance(f.seller, f.quote))
            assertEquals(Balance(f.seller, f.asset, Amount(4), Amount.ZERO), f.funds.currentBalance(f.seller, f.asset))
            assertEquals(2L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertTrue(f.matching.restingOrders(f.market.marketId).isEmpty())
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `앞 정산 응답 없이 두 결과를 보내고 누적 ACK 마지막 하나로 모두 회수한다`() {
        val f = Fixture()
        repeat(2) { f.produce() }
        f.transport.holdFunds = true
        f.agent.use {
            f.cycles(8)
            assertEquals(listOf(1L, 2L), f.transport.applies.map { (it.command as SplitResultDeliveryCommand.Apply).result.resultSequence })
            assertEquals(2, f.matching.recoveryState().resultEntries)
            assertTrue(f.transport.recordedAcks.isEmpty())
            f.transport.releaseFunds(onlyLast = true)
            f.cycles(10)
            assertEquals(listOf(2L), f.transport.recordedAcks.map { it.through })
            assertEquals(2L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            // 이미 누적 확인한 과거 correlation은 현재 ACK를 되돌리지 않는다.
            val old = f.transport.applies.first()
            f.transport.fundsConnection.ready += f.transport.reply(old, TradingServiceRole.FUNDS, "APPLIED", f.ack(1))
            f.cycles(2)
            assertEquals(listOf(2L), f.transport.recordedAcks.map { it.through })
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `자금 응답 유실은 같은 결과를 재전송하며 최초 금융 시각과 예약을 반복하지 않는다`() {
        val f = Fixture()
        val first = f.produce()
        f.transport.holdFunds = true
        f.agent.use {
            f.cycles(8)
            val before = f.funds.fundsRecoveryState()
            f.advance(f.config.resultDeliveryLimits.attemptTimeoutNs)
            f.cycles(1)
            assertTrue(f.transport.connections.all { it.closed })
            f.transport.holdFunds = false
            f.advance(f.config.resultDeliveryLimits.reconnectDelayNs)
            f.cycles(16)
            assertEquals(listOf(first, first), f.transport.applies.map { (it.command as SplitResultDeliveryCommand.Apply).result })
            assertEquals(
                assertNotNull(before.results).receipts.single().appliedAt,
                assertNotNull(f.funds.fundsRecoveryState().results).receipts.single().appliedAt,
            )
            assertEquals(Balance(f.buyer, f.quote, Amount(999), Amount(1)), f.funds.currentBalance(f.buyer, f.quote))
            assertEquals(1L, f.confirmed())
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `자기 ACK 응답 유실 뒤 확정 source를 읽어 회수한 결과를 되살리지 않는다`() {
        val f = Fixture()
        f.produce()
        f.transport.dropMatchingReplies = true
        f.agent.use {
            f.cycles(8)
            assertEquals(1L, f.confirmed())
            f.advance(f.config.resultDeliveryLimits.attemptTimeoutNs)
            f.cycles(1)
            f.transport.dropMatchingReplies = false
            f.advance(f.config.resultDeliveryLimits.reconnectDelayNs)
            f.cycles(16)
            assertEquals(1, f.transport.applies.size)
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertTrue(f.source.queries.count { it.from == 1L } >= 2)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `PRUNED 자금 응답도 정확한 typed 누적 ACK로만 회수한다`() {
        val f = Fixture()
        f.produce()
        f.transport.overrideFunds = { envelope -> f.transport.reply(envelope, TradingServiceRole.FUNDS, "PRUNED", f.ack(1)) }
        f.agent.use {
            f.cycles(15)
            assertEquals(1L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `요청 결과보다 낮은 자금 ACK와 제출보다 낮은 matching ACK는 완료로 인정하지 않는다`() {
        for (matchingReply in listOf(false, true)) {
            val f = Fixture()
            f.produce()
            if (matchingReply) {
                f.transport.overrideRecorded = { envelope ->
                    f.transport.reply(envelope, TradingServiceRole.MATCHING, "ACKNOWLEDGED", f.ack(0))
                }
            } else {
                f.transport.overrideFunds = { envelope -> f.transport.reply(envelope, TradingServiceRole.FUNDS, "APPLIED", f.ack(0)) }
            }
            f.agent.use {
                f.cycles(15)
                assertNotNull(f.agent.failure)
                assertEquals(0L, f.confirmed())
                assertEquals(1, f.matching.recoveryState().resultEntries)
            }
        }
    }

    @Test
    fun `잘못된 stream context와 미래 자금 ACK는 회수하지 않는다`() {
        for (kind in 0..2) {
            val f = Fixture()
            f.produce()
            val ack =
                when (kind) {
                    0 -> f.ack(1).copy(stream = f.stream.copy(ownershipEpoch = 2))
                    1 -> f.ack(1).copy(context = f.context.copy(ordinal = 1))
                    else -> f.ack(2)
                }
            f.transport.overrideFunds = { envelope -> f.transport.reply(envelope, TradingServiceRole.FUNDS, "APPLIED", ack) }
            f.agent.use {
                f.cycles(15)
                assertNotNull(f.agent.failure)
                assertEquals(0L, f.confirmed())
                assertEquals(1, f.matching.recoveryState().resultEntries)
                assertTrue(f.transport.recordedAcks.isEmpty())
            }
        }
    }

    @Test
    fun `오래된 조회 issued보다 앞선 정상 누적 ACK는 현재 source 발급을 다시 확인한다`() {
        val f = Fixture()
        f.produce()
        f.source.defer = true
        f.agent.use {
            f.cycles(5)
            val old = f.matching.readResults(f.stream, 1, 8, 2L * 1_024 * 1_024)
            f.produce()
            f.transport.overrideFunds = { envelope -> f.transport.reply(envelope, TradingServiceRole.FUNDS, "APPLIED", f.ack(2)) }
            f.source.defer = false
            checkNotNull(f.source.deferred).complete(old)
            f.cycles(15)
            assertEquals(2L, f.confirmed())
            assertTrue(f.source.queries.any { it.bytes == 1L })
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `발급 확인 조회가 진행되는 동안 더 높은 누적 ACK가 오면 다시 조회한다`() {
        val f = Fixture()
        f.produce()
        f.transport.holdFunds = true
        f.transport.overrideFunds = { envelope -> f.transport.reply(envelope, TradingServiceRole.FUNDS, "APPLIED", f.ack(2)) }
        f.source.defer = true
        f.agent.use {
            f.cycles(3)
            val firstRead = checkNotNull(f.source.deferred)
            firstRead.complete(f.matching.readResults(f.stream, 1, 8, 2L * 1_024 * 1_024))
            f.cycles(1)
            // 다음 빈 조회는 결과2가 생기기 전에 완료한 오래된 서비스 관찰이다.
            val emptyRead = checkNotNull(f.source.deferred)
            val empty = f.matching.readResults(f.stream, 2, 8, 2L * 1_024 * 1_024)
            f.produce()
            f.transport.releaseFunds()
            emptyRead.complete(empty)
            f.cycles(1)
            val issuedTwoRead = checkNotNull(f.source.deferred)
            assertEquals(
                1L,
                f.source.queries
                    .last()
                    .bytes,
            )
            val issuedTwo = f.matching.readResults(f.stream, 1, 1, 1)
            f.produce()
            f.transport.fundsConnection.ready +=
                f.transport.reply(f.transport.applies.single(), TradingServiceRole.FUNDS, "APPLIED", f.ack(3))
            f.advance(f.config.resultDeliveryLimits.ackDelayNs)
            f.cycles(2)
            // 최신 ACK는 하나만 보관하며 issued 검증 전에는 지연 기한이 지나도 제출하지 않는다.
            assertTrue(f.transport.recordedAcks.isEmpty())
            assertEquals(0L, f.confirmed())
            assertEquals(3, f.matching.recoveryState().resultEntries)
            f.source.defer = false
            issuedTwoRead.complete(issuedTwo)
            f.cycles(12)
            assertEquals(2, f.source.queries.count { it.bytes == 1L })
            assertEquals(listOf(3L), f.transport.recordedAcks.map { it.through })
            assertEquals(3L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `GAP은 보관한 앞 결과부터 다시 보내고 미래 순번을 건너뛰지 않는다`() {
        val f = Fixture()
        repeat(2) { f.produce() }
        var rejected = false
        f.transport.overrideFunds = { envelope ->
            val sequence = (envelope.command as SplitResultDeliveryCommand.Apply).result.resultSequence
            if (!rejected) {
                rejected = true
                f.transport.reply(envelope, TradingServiceRole.FUNDS, "GAP", expected = 1)
            } else {
                assertTrue(sequence >= 1)
                null
            }
        }
        f.agent.use {
            f.cycles(25)
            assertEquals(2L, f.confirmed())
            assertTrue(f.transport.applies.count { (it.command as SplitResultDeliveryCommand.Apply).result.resultSequence == 1L } >= 2)
            assertEquals(2, assertNotNull(f.funds.fundsRecoveryState().results).receipts.size)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `이미 회수한 GAP 순번은 자금 progress를 대조하고 뒤처진 복원은 중단한다`() {
        for (behind in listOf(false, true)) {
            val f = Fixture()
            val first = f.produce()
            f.funds.applyMatchingResult(first, Instant.EPOCH, f.config.settlementCalculator())
            f.matching.acknowledgeFundsSettled(f.ack(1))
            f.produce()
            var once = false
            f.transport.overrideFunds = { envelope ->
                if (!once) {
                    once = true
                    f.transport.reply(envelope, TradingServiceRole.FUNDS, "GAP", expected = 1)
                } else {
                    null
                }
            }
            f.transport.overrideProgress = { envelope ->
                f.transport.reply(envelope, TradingServiceRole.FUNDS, "PROGRESS", f.ack(if (behind) 0 else 1))
            }
            f.agent.use {
                f.cycles(30)
                assertEquals(1, f.transport.progressQueries)
                if (behind) {
                    assertNotNull(f.agent.failure)
                    assertEquals(1L, f.confirmed())
                    assertEquals(1, f.matching.recoveryState().resultEntries)
                } else {
                    assertNull(f.agent.failure)
                    assertEquals(2L, f.confirmed())
                    assertEquals(0, f.matching.recoveryState().resultEntries)
                }
            }
        }
    }

    @Test
    fun `NOT_READY와 offer backpressure 중에도 polling keepalive를 유지하고 같은 결과를 재개한다`() {
        val f = Fixture(limits = MatchingResultDeliveryLimits(maxInFlightEntries = 2))
        repeat(4) { f.produce() }
        f.transport.holdFunds = true
        f.agent.use {
            f.cycles(10)
            assertEquals(2, f.transport.applies.size)
            f.transport.applyOfferResult = Publication.BACK_PRESSURED
            f.transport.releaseFunds()
            f.advance(f.config.resultDeliveryLimits.keepAliveNs)
            f.cycles(1)
            assertTrue(f.transport.connections.all { it.polls > 0 && it.keepAlives > 0 })
            // 뒤 batch가 막혀도 마지막 ACK는 2ms 기한에서 flush되어야 한다.
            assertEquals(0L, f.confirmed())
            f.advance(f.config.resultDeliveryLimits.ackDelayNs - 1)
            f.cycles(1)
            assertEquals(0L, f.confirmed())
            f.advance(1)
            f.cycles(2)
            assertEquals(2L, f.confirmed())
            assertEquals(2, f.matching.recoveryState().resultEntries)
            f.transport.applyOfferResult = null
            f.transport.holdFunds = false
            var once = false
            f.transport.overrideFunds = { envelope ->
                if (!once) {
                    once = true
                    f.transport.reply(envelope, TradingServiceRole.FUNDS, "NOT_READY")
                } else {
                    null
                }
            }
            f.cycles(2)
            f.advance(f.config.resultDeliveryLimits.busyMaxDelayNs)
            f.cycles(20)
            assertEquals(4L, f.confirmed())
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `전송이 두 번 거절되어도 같은 결과의 바이트와 요청 번호를 유지한다`() {
        val f = Fixture()
        f.produce()
        f.transport.applyOfferResult = Publication.BACK_PRESSURED
        f.agent.use {
            f.cycles(5)
            val connection = f.transport.fundsConnection

            fun applyOffers() =
                connection.offers.filter {
                    f.transport.codec
                        .decode(it)
                        .command is SplitResultDeliveryCommand.Apply
                }

            val first = applyOffers().first()
            val beforeAdminAction = applyOffers().size
            assertTrue(f.transport.applies.isEmpty())
            f.transport.applyOfferResult = Publication.ADMIN_ACTION
            f.cycles(2)
            assertTrue(applyOffers().size > beforeAdminAction)
            assertTrue(f.transport.applies.isEmpty())
            assertEquals(1, f.matching.recoveryState().resultEntries)

            f.transport.applyOfferResult = null
            f.cycles(10)
            val offers = applyOffers()
            assertTrue(offers.size > beforeAdminAction + 2)
            offers.forEach { assertContentEquals(first, it) }
            assertEquals(
                listOf(
                    f.transport.codec
                        .decode(first)
                        .correlationId,
                ),
                offers
                    .map {
                        f.transport.codec
                            .decode(it)
                            .correlationId
                    }.distinct(),
            )
            assertEquals(1, f.transport.applies.size)
            assertEquals(1L, f.confirmed())
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `연결이나 peer 확인 응답이 끝나지 않으면 기한 뒤에만 다시 연결한다`() {
        for (waitingForConnection in listOf(true, false)) {
            val f = Fixture()
            f.produce()
            f.transport.deferConnect = waitingForConnection
            f.transport.dropDescriptions = !waitingForConnection
            f.agent.use {
                f.cycles(2)
                val attempts = f.transport.attempts.toList()
                val connections = f.transport.connections.toList()
                assertEquals(2, attempts.size)
                assertTrue(f.transport.applies.isEmpty())

                f.advance(f.config.resultDeliveryLimits.attemptTimeoutNs - 1)
                f.cycles(1)
                assertEquals(2, f.transport.attempts.size)
                if (waitingForConnection) {
                    assertTrue(attempts.none { it.closed })
                } else {
                    assertTrue(connections.none { it.closed })
                }
                f.advance(1)
                f.cycles(1)
                assertTrue(attempts.all { it.closed })
                if (!waitingForConnection) assertTrue(connections.all { it.closed })
                assertEquals(
                    if (waitingForConnection) {
                        "split result peer connection attempt timed out"
                    } else {
                        "split result peer description timed out"
                    },
                    f.agent.diagnostic,
                )
                assertTrue(f.transport.applies.isEmpty())
                assertEquals(1, f.matching.recoveryState().resultEntries)

                f.transport.deferConnect = false
                f.transport.dropDescriptions = false
                f.advance(f.config.resultDeliveryLimits.reconnectDelayNs - 1)
                f.cycles(1)
                assertEquals(2, f.transport.attempts.size)
                f.advance(1)
                f.cycles(15)
                assertEquals(4, f.transport.attempts.size)
                assertEquals(1, f.transport.applies.size)
                assertEquals(1L, f.confirmed())
                assertNull(f.agent.failure)
            }
        }
    }

    @Test
    fun `poll 중 다시 연결하면 닫은 연결을 더 쓰지 않고 늦은 응답을 버린다`() {
        val f = Fixture()
        f.produce()
        var rejectFirstAck = true
        f.transport.overrideRecorded = { envelope ->
            if (rejectFirstAck) {
                rejectFirstAck = false
                f.transport.reply(envelope, TradingServiceRole.MATCHING, "NOT_READY")
            } else {
                null
            }
        }
        f.agent.use {
            repeat(10) {
                if (f.transport.recordedAcks.isEmpty()) f.cycles(1)
            }
            assertEquals(listOf(1L), f.transport.recordedAcks.map { it.through })
            val connections = f.transport.connections.toList()
            val matching = connections.single { it.role == TradingServiceRole.MATCHING }
            val request = matching.offers.map { f.transport.codec.decode(it) }.single { it.command is SplitResultDeliveryCommand.RecordAck }
            val offers = matching.offers.size
            val keepAlives = matching.keepAlives

            // keepalive 기한에 도착한 poll 안에서 NOT_READY가 연결을 닫는다.
            f.advance(f.config.resultDeliveryLimits.keepAliveNs)
            f.cycles(1)
            assertTrue(connections.all { it.closed })
            assertEquals(offers, matching.offers.size)
            assertEquals(keepAlives, matching.keepAlives)
            assertEquals(0L, f.confirmed())
            assertEquals(1, f.matching.recoveryState().resultEntries)
            assertEquals("matching result ACK peer is not ready", f.agent.diagnostic)

            // 이전 세션의 응답은 peer 검증에 들어가기 전부터 무시해야 한다.
            matching.onReply(
                f.transport.reply(request, TradingServiceRole.MATCHING, "ACKNOWLEDGED", f.ack(1)).copy(topologySha256 = "f".repeat(64)),
            )
            assertNull(f.agent.failure)
            assertEquals(0L, f.confirmed())
            f.advance(f.config.resultDeliveryLimits.reconnectDelayNs)
            f.cycles(15)
            assertEquals(offers, matching.offers.size)
            assertEquals(keepAlives, matching.keepAlives)
            assertEquals(1L, f.confirmed())
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `실제 frame 예산과 준비 상계가 건수 창보다 먼저 차면 다음 결과를 보존한다`() {
        val f =
            Fixture(
                limits = MatchingResultDeliveryLimits(maxReadEntries = 64, maxInFlightEntries = 128, maxInFlightBytes = 7_000),
                maxSingleResultBytes = 4_096,
                maxResultEvents = 1,
                batchEnabled = true,
            )
        repeat(64) { f.produce() }
        f.transport.holdFunds = true
        f.agent.use {
            f.cycles(12)
            val deliveredEntries =
                f.transport.applies.sumOf {
                    when (val command = it.command) {
                        is SplitResultDeliveryCommand.Apply -> 1
                        is SplitResultDeliveryCommand.ApplyBatch -> command.results.size
                        else -> error("expected a result delivery")
                    }
                }
            assertTrue(deliveredEntries in 1..63)
            val bytes =
                f.transport.applies.sumOf {
                    f.transport.codec
                        .encode(it.correlationId, it.command)
                        .size
                }
            assertTrue(bytes + f.config.resultDeliveryLimits.controlReserve(f.config) <= 7_000)
            assertEquals(64, f.matching.recoveryState().resultEntries)
            assertEquals(0L, f.confirmed())
            f.transport.releaseFunds()
            f.transport.holdFunds = false
            f.cycles(30)
            assertEquals(64L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `정산 ACK offer만 막혀도 자금 처리는 진행하고 source는 보존된다`() {
        val f = Fixture(limits = MatchingResultDeliveryLimits(maxInFlightEntries = 1))
        repeat(4) { f.produce() }
        f.transport.ackOfferResult = Publication.BACK_PRESSURED
        f.agent.use {
            f.cycles(25)
            assertEquals(4, f.transport.applies.size)
            assertEquals(4, f.matching.recoveryState().resultEntries)
            assertEquals(0L, f.confirmed())
            assertEquals(4L, f.funds.matchingSettlementAck(f.stream)?.through)
            f.transport.ackOfferResult = null
            f.advance(f.config.resultDeliveryLimits.ackDelayNs)
            f.cycles(15)
            assertEquals(4L, f.confirmed())
            assertEquals(0, f.matching.recoveryState().resultEntries)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `세대 변경은 늦은 조회와 응답을 버리고 팔로워 동안 새 송신을 막는다`() {
        val f = Fixture()
        f.produce()
        f.source.defer = true
        f.agent.use {
            f.cycles(5)
            val deferred = checkNotNull(f.source.deferred)
            f.source.generation = null
            f.cycles(3)
            assertTrue(deferred.isCancelled)
            assertTrue(f.transport.connections.all { it.closed })
            assertTrue(f.transport.applies.isEmpty())
            f.source.defer = false
            f.source.generation = 2
            f.cycles(15)
            assertEquals(1L, f.confirmed())
            val old = f.transport.connections.first { it.role == TradingServiceRole.FUNDS }
            old.onReply(f.transport.reply(f.transport.applies.single(), TradingServiceRole.FUNDS, "APPLIED", f.ack(2)))
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `음수 nanoTime과 기한 경계에서도 연결 재시도는 지연을 정확히 지킨다`() {
        val f = Fixture()
        f.now = -1_000_000_000_000L
        f.produce()
        f.transport.applyOfferResult = Publication.NOT_CONNECTED
        f.agent.use {
            f.cycles(8)
            val count = f.transport.connections.size
            f.advance(f.config.resultDeliveryLimits.reconnectDelayNs - 1)
            f.cycles(1)
            assertEquals(count, f.transport.connections.size)
            f.transport.applyOfferResult = null
            f.advance(1)
            f.cycles(15)
            assertEquals(1L, f.confirmed())
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `마지막 Long 결과 뒤에는 null cursor로 끝나며 0으로 돌아가지 않는다`() {
        val f = Fixture()
        val original = f.produce()
        val lastInput = original.input.copy(dispatchSequence = Long.MAX_VALUE)
        val last =
            MatchingResultEnvelope(
                original.stream,
                Long.MAX_VALUE,
                lastInput,
                original.outcome,
                original.reason,
                original.engineSequenceBefore,
                original.engineSequenceAfter,
                original.events,
                original.effects.map { it.copy(origin = lastInput) },
            )
        f.source.overrideRead = { query ->
            when (query.from) {
                1L -> {
                    MatchingResultRead(
                        MatchingResultReadStatus.PRUNED,
                        fundsSettledThrough = Long.MAX_VALUE - 1,
                        resultIssued = Long.MAX_VALUE,
                        nextSequence = Long.MAX_VALUE,
                    )
                }

                Long.MAX_VALUE -> {
                    MatchingResultRead(
                        MatchingResultReadStatus.BATCH,
                        listOf(last),
                        Long.MAX_VALUE - 1,
                        Long.MAX_VALUE,
                        nextSequence = null,
                    )
                }

                else -> {
                    error("wrapped cursor: ${query.from}")
                }
            }
        }
        f.transport.overrideFunds = { envelope -> f.transport.reply(envelope, TradingServiceRole.FUNDS, "APPLIED", f.ack(Long.MAX_VALUE)) }
        f.transport.overrideRecorded = { envelope ->
            f.transport.reply(envelope, TradingServiceRole.MATCHING, "ACKNOWLEDGED", f.ack(Long.MAX_VALUE), issued = Long.MAX_VALUE)
        }
        f.agent.use {
            f.cycles(15)
            assertEquals(listOf(1L, Long.MAX_VALUE), f.source.queries.map { it.from })
            assertEquals(1, f.transport.applies.size)
            assertNull(f.agent.failure)
        }
    }

    @Test
    fun `한 건조차 못 읽는 응답과 잘못된 peer는 성공으로 숨기지 않는다`() {
        val small = Fixture()
        small.produce()
        small.source.overrideRead = {
            MatchingResultRead(MatchingResultReadStatus.BATCH_TOO_SMALL, resultIssued = 1, requiredBytes = 3_000_000)
        }
        small.agent.use {
            small.cycles(10)
            assertNotNull(small.agent.failure)
            assertTrue(small.transport.applies.isEmpty())
        }
        val wrong = Fixture()
        wrong.produce()
        wrong.transport.wrongTopology = true
        wrong.agent.use {
            assertFailsWith<IllegalArgumentException> { wrong.cycles(5) }
            assertEquals(1, wrong.matching.recoveryState().resultEntries)
            assertTrue(wrong.transport.applies.isEmpty())
        }
    }

    @Test
    fun `미지원 전송 한도는 연결 생성 전에 거절한다`() {
        val f = Fixture()
        f.agent.use {
            assertFailsWith<IllegalArgumentException> {
                MatchingResultDeliveryAgent(
                    f.config,
                    f.source,
                    f.fundsEndpoint,
                    f.matchingEndpoint,
                    limits = f.config.resultDeliveryLimits.copy(maxReadEntries = 1),
                    connectionFactory = f.transport,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                f.config.resultDeliveryLimits
                    .copy(maxReadBytes = 1)
                    .requireCompatible(f.config)
            }
            assertFailsWith<IllegalArgumentException> {
                f.config.resultDeliveryLimits
                    .copy(maxInFlightBytes = 1)
                    .requireCompatible(f.config)
            }
            assertFailsWith<IllegalArgumentException> { f.config.resultDeliveryLimits.copy(maxReadEntries = 97) }
            assertEquals(
                129,
                f.config.resultDeliveryLimits
                    .copy(maxInFlightEntries = 129)
                    .maxInFlightEntries,
            )
            assertFailsWith<IllegalArgumentException> { f.config.resultDeliveryLimits.copy(maxInFlightEntries = 1_025) }
            assertTrue(f.transport.connections.isEmpty())
        }
    }

    @Test
    fun `자금 연결이 닫혀도 매칭 연결에서 예정된 만료를 요청한다`() {
        val fixture = Fixture(batchEnabled = true)
        fixture.agent.use {
            fixture.cycles(8)
            val matching = fixture.transport.connections.single { it.role == TradingServiceRole.MATCHING }
            fixture.transport.fundsConnection.closed = true
            fixture.source.deadline = 1
            fixture.cycles(1)
            assertEquals(1, fixture.transport.expirations)
            fixture.cycles(1)
            fixture.advance(fixture.config.resultDeliveryLimits.busyMaxDelayNs - 1)
            fixture.cycles(1)
            assertEquals(1, fixture.transport.expirations)
            fixture.advance(1)
            fixture.cycles(1)
            assertEquals(2, fixture.transport.expirations)
            assertFalse(matching.closed)
            assertNull(fixture.agent.failure)
        }
    }

    @Test
    fun `연결 생성 offer poll keepalive close는 결과 작업 스레드 하나가 소유한다`() {
        val f = Fixture()
        f.produce()
        f.agent.start()
        try {
            assertTrue(f.transport.offeredApply.await(3, TimeUnit.SECONDS))
        } finally {
            f.agent.close()
        }
        assertEquals(1, f.transport.ownerThreads.size)
        val owner = f.transport.ownerThreads.single()
        assertEquals("matching-result-delivery", owner.name)
        assertFalse(owner.isAlive)
        assertTrue(f.transport.connections.all { it.closed })
        assertNull(f.agent.failure)
    }

    private class Fixture(
        limits: MatchingResultDeliveryLimits = MatchingResultDeliveryLimits(),
        maxSingleResultBytes: Long = 1L * 1_024 * 1_024,
        maxResultEvents: Int = 1_024,
        batchEnabled: Boolean = false,
        dispatchBytes: Long = 65_536,
        buyerOpeningBalance: Long = 1_000,
        sellerOpeningBalance: Long = 5,
        compactGtcResult32Enabled: Boolean = false,
    ) {
        val quote = AssetId("QUOTE")
        val asset = AssetId("A")
        val buyer = UserId("buyer")
        val seller = UserId("seller")
        val market = MarketDefinition(MarketId("A-QUOTE"), asset, quote, 0)
        val context =
            TradingMarketContext(
                market,
                TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)),
                0,
            )
        private val manifest =
            TradingClusterManifest(
                ClusterLineage(1, 2),
                "result-worker-unit",
                "0".repeat(64),
                "1".repeat(64),
                7,
                listOf(context),
                TradingResourceLimits(),
            )
        private val topology = TradingRoleTopology(manifest, listOf(TradingMarketAssignment(market.marketId, ClusterLineage(3, 4), 1)))
        private val fundsDeclaration =
            TradingRoleDeclaration(TradingServiceRole.FUNDS, manifest.lineage, 7, listOf(context), mapOf(market.marketId to 1L))
        private val matchingDeclaration =
            TradingRoleDeclaration(TradingServiceRole.MATCHING, ClusterLineage(3, 4), 7, listOf(context), mapOf(market.marketId to 1L))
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
                        mapOf(market.marketId to MarketMatchingIntakeLimits()),
                        maxSingleResultBytes = maxSingleResultBytes,
                        maxResultEvents = maxResultEvents,
                    ),
                resultDeliveryLimits = limits,
                inputContractVersion = if (batchEnabled) 2 else 1,
                transferBatchEnabled = batchEnabled,
                compactResultBatchEnabled = compactGtcResult32Enabled,
                compactGtcResult32Enabled = compactGtcResult32Enabled,
            )
        val funds =
            config.funds().also {
                it.initialize(manifest)
                it.prepareDevelopmentBalance(OpeningBalance("buyer-opening", buyer, quote, Amount(buyerOpeningBalance)), Instant.EPOCH)
                it.prepareDevelopmentBalance(OpeningBalance("seller-opening", seller, asset, Amount(sellerOpeningBalance)), Instant.EPOCH)
                it.rotateEpoch(buyer, 0, 0)
                it.rotateEpoch(seller, 0, 0)
            }
        val matching = config.matching().also { it.initialize() }
        val stream = config.matchingConfiguration.resultStream(market.marketId)
        val fundsEndpoint = SplitOrderDeliveryEndpoint("/unused-driver", "0=funds:2000", "localhost:2007", 198)
        val matchingEndpoint = SplitOrderDeliveryEndpoint("/unused-driver", "0=matching:3000", "localhost:3007", 199)
        val source = Source(this)
        val transport = Transport(this)
        var now = 1L
        private var buyerToken = 1L
        private var sellerToken = 1L
        private var dispatchSequence = 1L
        val agent =
            MatchingResultDeliveryAgent(
                config,
                source,
                fundsEndpoint,
                matchingEndpoint,
                connectionFactory = transport,
                nanoTime = { now },
            )

        fun produce(
            quantity: Long = 1,
            price: Long = 1,
            side: Side = Side.BUY,
        ): MatchingResultEnvelope {
            val user = if (side == Side.BUY) buyer else seller
            val token = if (side == Side.BUY) buyerToken++ else sellerToken++
            assertIs<AdmissionReply.Recorded>(
                funds.admit(
                    RequestToken(user, 0, 1, token),
                    OrderIntent(market.marketId, 7, side, OrderType.LIMIT, TimeInForce.GTC, Price(price), Quantity(quantity)),
                    Instant.EPOCH,
                ),
            )
            val dispatch =
                funds
                    .pendingDispatch(
                        config.dispatchConfiguration.stream(market.marketId),
                        dispatchSequence++,
                        1,
                        256L * 1_024,
                    ).entries
                    .single()
            return assertNotNull(matching.apply(dispatch).result)
        }

        fun ack(through: Long) = MatchingFundsSettledAck(stream, through, context)

        fun confirmed() =
            matching
                .recoveryState()
                .streams
                .single()
                .fundsSettledThrough

        fun issued() =
            matching
                .recoveryState()
                .streams
                .single()
                .resultIssued

        fun cycles(count: Int) {
            repeat(count) { agent.doWork() }
        }

        fun advance(ns: Long) {
            now += ns
        }
    }

    private data class Query(
        val from: Long,
        val entries: Int,
        val bytes: Long,
    )

    private class Source(
        val f: Fixture,
    ) : MatchingResultSource {
        var generation: Long? = 1
        var defer = false
        var deferred: CompletableFuture<MatchingResultRead>? = null
        var overrideRead: ((Query) -> MatchingResultRead)? = null
        val queries = mutableListOf<Query>()

        override fun activeResultGeneration() = generation

        var deadline: Long? = null

        override fun expirationDeadline(generation: Long): Long? = deadline.takeIf { this.generation == generation }

        override fun readResults(
            generation: Long,
            stream: MatchingResultStream,
            fromSequence: Long,
            maxEntries: Int,
            maxBytes: Long,
        ): CompletableFuture<MatchingResultRead> {
            assertEquals(this.generation, generation)
            val query = Query(fromSequence, maxEntries, maxBytes)
            queries += query
            if (defer) return CompletableFuture<MatchingResultRead>().also { deferred = it }
            return CompletableFuture.completedFuture(
                overrideRead?.invoke(query) ?: f.matching.readResults(stream, fromSequence, maxEntries, maxBytes),
            )
        }
    }

    private class Transport(
        val f: Fixture,
    ) : SplitResultDeliveryConnectionFactory {
        val codec = SplitResultDeliveryCodec(f.config.inputContractVersion)
        val connections = mutableListOf<Connection>()
        val attempts = mutableListOf<Attempt>()
        val ownerThreads = ConcurrentHashMap.newKeySet<Thread>()
        val offeredApply = CountDownLatch(1)
        val applies = mutableListOf<SplitResultDeliveryEnvelope>()
        val recordedAcks = mutableListOf<MatchingFundsSettledAck>()
        var expirations = 0
        var progressQueries = 0
        var holdFunds = false
        var dropMatchingReplies = false
        var deferConnect = false
        var dropDescriptions = false
        var wrongTopology = false
        var applyOfferResult: Long? = null
        var ackOfferResult: Long? = null
        var overrideFunds: ((SplitResultDeliveryEnvelope) -> SplitResultDeliveryReply?)? = null
        var overrideRecorded: ((SplitResultDeliveryEnvelope) -> SplitResultDeliveryReply?)? = null
        var overrideProgress: ((SplitResultDeliveryEnvelope) -> SplitResultDeliveryReply?)? = null
        val fundsConnection get() = connections.last { it.role == TradingServiceRole.FUNDS && !it.closed }

        override fun begin(
            endpoint: SplitOrderDeliveryEndpoint,
            timeoutNs: Long,
            onReply: (SplitResultDeliveryReply) -> Unit,
        ): SplitResultDeliveryConnectAttempt {
            ownerThreads += Thread.currentThread()
            val connection = Connection(if (endpoint.clusterId == 198) TradingServiceRole.FUNDS else TradingServiceRole.MATCHING, onReply)
            connections += connection
            return Attempt(connection).also { attempts += it }
        }

        inner class Attempt(
            private val connection: Connection,
        ) : SplitResultDeliveryConnectAttempt {
            var closed = false

            override fun poll(): SplitResultDeliveryConnection? {
                ownerThreads += Thread.currentThread()
                check(!closed)
                return if (deferConnect) null else connection
            }

            override fun close() {
                ownerThreads += Thread.currentThread()
                closed = true
            }
        }

        fun reply(
            envelope: SplitResultDeliveryEnvelope,
            role: TradingServiceRole,
            code: String,
            ack: MatchingFundsSettledAck? = null,
            expected: Long? = null,
            issued: Long? = if (role == TradingServiceRole.MATCHING) f.issued() else null,
        ) = SplitResultDeliveryReply(
            envelope.correlationId,
            code,
            role,
            if (role == TradingServiceRole.FUNDS) f.config.fundsLineage else f.config.matchingLineage,
            if (wrongTopology) "f".repeat(64) else f.config.resultTopologySha256,
            1,
            ack,
            expected,
            issued,
            TradingLifecycle.RUNNING,
        )

        fun releaseFunds(onlyLast: Boolean = false) {
            connections.filter { it.role == TradingServiceRole.FUNDS && !it.closed }.forEach { connection ->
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
            val onReply: (SplitResultDeliveryReply) -> Unit,
        ) : SplitResultDeliveryConnection {
            var closed = false
            var polls = 0
            var keepAlives = 0
            val offers = mutableListOf<ByteArray>()
            val ready = ArrayDeque<SplitResultDeliveryReply>()
            val held = mutableListOf<SplitResultDeliveryReply>()
            override val isClosed get() = closed

            override fun offer(bytes: ByteArray): Long {
                ownerThreads += Thread.currentThread()
                offers += bytes.copyOf()
                check(!closed)
                val envelope = codec.decode(bytes)
                when (val command = envelope.command) {
                    SplitResultDeliveryCommand.DescribePeer -> {
                        if (!dropDescriptions) ready += reply(envelope, role, "DESCRIBED")
                    }

                    is SplitResultDeliveryCommand.Apply -> {
                        applyOfferResult?.let { return it }
                        applies += envelope
                        offeredApply.countDown()
                        val response =
                            overrideFunds?.invoke(envelope) ?: f.funds
                                .applyMatchingResult(command.result, Instant.ofEpochMilli(123), f.config.settlementCalculator())
                                .let {
                                    reply(envelope, role, it.status.name, it.ack, it.expectedSequence)
                                }
                        if (holdFunds) held += response else ready += response
                    }

                    is SplitResultDeliveryCommand.ApplyBatch -> {
                        applyOfferResult?.let { return it }
                        applies += envelope
                        offeredApply.countDown()
                        val response =
                            overrideFunds?.invoke(envelope) ?: f.funds
                                .applyMatchingResultBatch(command.results, Instant.ofEpochMilli(123), f.config.settlementCalculator(), 64)
                                .let { applied ->
                                    val code =
                                        if (applied.status == FundsResultStatus.RETRYABLE_CAPACITY) {
                                            "NOT_READY"
                                        } else {
                                            applied.status.name
                                        }
                                    reply(envelope, role, code, applied.ack, applied.expectedSequence)
                                }
                        if (holdFunds) held += response else ready += response
                    }

                    is SplitResultDeliveryCommand.Progress -> {
                        progressQueries++
                        ready +=
                            overrideProgress?.invoke(envelope)
                                ?: reply(envelope, role, "PROGRESS", f.funds.matchingSettlementAck(command.stream))
                    }

                    SplitResultDeliveryCommand.ExpireDue -> {
                        expirations++
                        if (!dropMatchingReplies) ready += reply(envelope, role, "APPLIED")
                    }

                    is SplitResultDeliveryCommand.RecordAck -> {
                        ackOfferResult?.let { return it }
                        recordedAcks += command.ack
                        val response =
                            overrideRecorded?.invoke(envelope) ?: f.matching.acknowledgeFundsSettled(command.ack).let {
                                reply(envelope, role, it.status.name, command.ack.copy(through = it.fundsSettledThrough))
                            }
                        if (!dropMatchingReplies) ready += response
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
