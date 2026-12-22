package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.application.model.ConfiguredMarket
import com.exchange.core.api.market.application.model.MarketRegistry
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.aeron.archive.ArchiveProjectionFacts
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveContinuityException
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryTransport
import com.exchange.core.api.trading.infrastructure.aeron.feed.PublicOrderBookWorker
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.market.marketActivationManifest
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitOrderDeliveryEndpoint
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectAttempt
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnection
import com.exchange.core.api.trading.infrastructure.aeron.transport.SplitResultDeliveryConnectionFactory
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitResultCommand
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryReply
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryReply
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsRoleSnapshotCodec
import com.exchange.core.api.trading.infrastructure.recovery.backup.RemoteAeronBackup
import com.exchange.core.api.trading.infrastructure.recovery.backup.RemoteAeronBackupSettings
import com.exchange.core.api.trading.infrastructure.recovery.backup.SplitRemoteRecoveryWriter
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryFiles
import com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRemoteRecoveryProgress
import com.exchange.core.api.trading.infrastructure.recovery.proof.RemotePrefixProof
import com.exchange.core.api.trading.infrastructure.recovery.remoteTestProof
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
import com.exchange.core.matching.event.OrderEnteredBook
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.funding.BoundedFundingState
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.recovery.FundsRoleRecoveryState
import com.exchange.core.trading.history.checkpoint.BoundedFundingRecoveryState
import com.exchange.core.trading.history.query.QueryFactsAckStatus
import com.exchange.core.trading.history.query.QueryRetentionConfiguration
import com.exchange.core.trading.history.query.QueryRetentionLimits
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.protocol.MarketMatchingIntakeLimits
import com.exchange.core.trading.protocol.MatchingIntakeLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.protocol.dispatch.FundsDispatchReadStatus
import com.exchange.core.trading.protocol.dispatch.FundsMatchingAppliedAck
import com.exchange.core.trading.protocol.dispatch.MarketFundsDispatchLimits
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultReadStatus
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.TradingLifecycle
import com.exchange.core.trading.request.inbox.CancelInboxLookup
import com.exchange.core.trading.request.inbox.InboxRejection
import com.exchange.core.trading.request.inbox.TradingCancelInboxEntrySnapshot
import com.exchange.core.trading.request.inbox.TradingInboxChannelSnapshot
import com.exchange.core.trading.request.inbox.TradingInboxSnapshot
import com.exchange.core.trading.request.inbox.TradingRequestInbox
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.ExclusivePublication
import io.aeron.Image
import io.aeron.cluster.service.ClientSession
import io.aeron.cluster.service.Cluster
import io.aeron.logbuffer.FragmentHandler
import io.aeron.logbuffer.FrameDescriptor
import io.aeron.logbuffer.Header
import org.agrona.DirectBuffer
import org.agrona.concurrent.AgentTerminationException
import org.agrona.concurrent.IdleStrategy
import org.agrona.concurrent.UnsafeBuffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 실제 역할 소유자를 callback에서 적용한다. 송수신과 Archive 대신 바이트 경계만 통제하는 단위 검사다. */
class SplitTradingClusterAdapterTest {
    private val codec = SplitOrderDeliveryCodec()
    private val resultCodec = SplitResultDeliveryCodec()
    private val user = UserId("buyer")
    private val quote = AssetId("QUOTE")
    private val market = MarketDefinition(MarketId("BASE-QUOTE"), AssetId("BASE"), quote, 0)
    private val configuration = configuration()
    private val stream = configuration.dispatchConfiguration.stream(market.marketId)
    private val timestamp = 1_793_664_000_000L

    @Test
    fun `매칭 결과 코덱의 버전이 다른 노드는 시작하지 않는다`() {
        val error =
            assertFailsWith<IllegalArgumentException> {
                SplitTradingClusterAdapter(
                    TradingServiceRole.FUNDS,
                    configuration(inputContractVersion = 2),
                    resultCodec = SplitResultDeliveryCodec(inputContractVersion = 1),
                )
            }
        assertEquals("result input contract differs", error.message)
    }

    @Test
    fun `압축 지원이 없는 자금 노드는 지정가 IOC 묶음만 거절한다`() {
        val funds = fixture(TradingServiceRole.FUNDS, settings = configuration(inputContractVersion = 2))
        prepare(funds, openingAmount = 10_000)
        val before = funds.replies.size

        funds.replayBytes(admissionBatch(timeInForce = TimeInForce.IOC))

        assertEquals(List(32) { "LIMIT_IOC_BATCH_DISABLED" }, funds.replies.drop(before).map { it.code })
        assertEquals(Balance(user, quote, Amount(10_000), Amount.ZERO), funds.funds().currentBalance(user, quote))
        assertEquals("ACCEPTED", funds.command(admit(1, 1, TimeInForce.IOC)).code)
        assertEquals(Balance(user, quote, Amount(9_900), Amount(100)), funds.funds().currentBalance(user, quote))
    }

    @Test
    fun `접수 32건은 같은 확정 위치에서 개별 응답을 만들고 전체 재시도에도 예약을 늘리지 않는다`() {
        val settings = configuration(inputContractVersion = 2)
        val funds = fixture(TradingServiceRole.FUNDS, settings = settings)
        prepare(funds, openingAmount = 10_000)
        val bytes = admissionBatch()
        val before = funds.replies.size

        funds.replayBytes(bytes)

        val accepted = funds.replies.drop(before)
        assertEquals((100L..131L).toList(), accepted.map { it.correlationId })
        assertEquals(List(32) { "ACCEPTED" }, accepted.map { it.code })
        val controls = accepted.map { assertNotNull(it.control) }
        val receipts = controls.map { assertNotNull(it.admission) }
        assertEquals((100L..131L).toList(), controls.map { it.correlationId })
        assertEquals((1L..32L).toList(), receipts.map { it.admissionSequence })
        assertEquals(setOf(funds.position), accepted.map { it.appliedLogPosition }.toSet())
        assertEquals(setOf(funds.position), controls.map { it.appliedLogPosition }.toSet())
        assertEquals(Balance(user, quote, Amount(6_800), Amount(3_200)), funds.funds().currentBalance(user, quote))
        val originalDispatch = funds.read(1).entries

        funds.replayBytes(bytes)

        val repeated = funds.replies.takeLast(32)
        assertEquals(accepted.map { it.correlationId }, repeated.map { it.correlationId })
        assertEquals(receipts, repeated.map { assertNotNull(it.control).admission })
        assertEquals(originalDispatch, funds.read(1).entries)
        assertEquals(32L, funds.funds().progress().lastAdmissionSequence)
        assertEquals(
            32,
            funds
                .funds()
                .fundsRecoveryState()
                .financial.inbox.channels
                .single()
                .entries.size,
        )
        assertEquals(Balance(user, quote, Amount(6_800), Amount(3_200)), funds.funds().currentBalance(user, quote))
        assertTrue(funds.service.tradingReady)
        assertTrue(funds.failures.isEmpty())
    }

    @Test
    fun `시장가 묶음 형식이 꺼진 토폴로지는 예약 전에 모든 행을 거절한다`() {
        val funds = fixture(TradingServiceRole.FUNDS, settings = configuration(inputContractVersion = 2))
        prepare(funds, openingAmount = 10_000)
        val intent = OrderIntent(market.marketId, 7, Side.BUY, OrderType.MARKET, TimeInForce.IOC, null, null, Amount(101))
        val commands = (1L..32L).map { sequence -> control(BoundedTradingCommand.Admit(RequestToken(user, 0, 1, sequence), intent)) }
        val encoder = SplitOrderDeliveryCodec(inputContractVersion = 2, sharedAdmissionRequests = true)
        val bytes = assertNotNull(encoder.encodeSharedAdmissionBatch(100, commands, SplitOrderDeliveryCodec.MAX_SHARED_ADMISSION_BYTES))

        val before = funds.replies.size
        funds.replayBytes(bytes)

        assertEquals(List(32) { "MARKET_BATCH_DISABLED" }, funds.replies.drop(before).map { it.code })
        assertEquals(Balance(user, quote, Amount(10_000), Amount.ZERO), funds.funds().currentBalance(user, quote))
        assertEquals(0L, funds.funds().progress().lastAdmissionSequence)
    }

    @Test
    fun `묶음 응답을 보내지 못하면 같은 영수증을 개별 응답으로 보낸다`() {
        val funds = fixture(TradingServiceRole.FUNDS, settings = configuration(inputContractVersion = 2))
        prepare(funds, openingAmount = 10_000)
        val bytes = admissionBatch(batchAcceptedReplies = true)
        var from = funds.replies.size
        var frames = funds.orderReplyFrames
        funds.replayBytes(bytes)
        val original = funds.replies.drop(from).map { assertNotNull(it.control).admission }
        assertEquals(32, original.size)
        assertEquals(1, funds.orderReplyFrames - frames)

        from = funds.replies.size
        frames = funds.orderReplyFrames
        funds.blockBatchedOffers = true
        funds.replayBytes(bytes)
        assertEquals(32, funds.orderReplyFrames - frames)
        assertEquals(original, funds.replies.drop(from).map { assertNotNull(it.control).admission })
        assertEquals(Balance(user, quote, Amount(6_800), Amount(3_200)), funds.funds().currentBalance(user, quote))
    }

    @Test
    fun `정산 순번을 요청한 묶음에는 접수나 매칭 단계가 아닌 자금 확정 순번만 담는다`() {
        val settings = configuration(inputContractVersion = 2)
        val funds = fixture(TradingServiceRole.FUNDS, settings = settings, results = true)
        val matching = fixture(TradingServiceRole.MATCHING, settings = settings, results = true)
        prepare(funds, openingAmount = 10_000)
        matching.initialize()
        val bytes = admissionBatch(batchAcceptedReplies = true, includeSettlementProgress = true)

        funds.replayBytes(bytes)
        val original = funds.replies.takeLast(32)
        assertEquals(0L, original.first().settlementProgress?.settledThrough)
        assertEquals(market.marketId, original.first().settlementProgress?.marketId)
        assertTrue(original.drop(1).all { it.settlementProgress == null })

        matching.command(SplitOrderDeliveryCommand.Apply(funds.read(1).entries.first()))
        val result = matching.readResult(1).entries.single()
        funds.replayBytes(bytes)
        assertEquals(
            0L,
            funds.replies
                .takeLast(32)
                .first()
                .settlementProgress
                ?.settledThrough,
        )

        assertEquals("APPLIED", funds.resultCommand(SplitResultDeliveryCommand.Apply(result)).code)
        funds.replayBytes(bytes)
        val observed = funds.replies.takeLast(32)
        assertEquals(1L, observed.first().settlementProgress?.settledThrough)
        assertEquals(settings.fundsLineage, observed.first().lineage)
        assertEquals(funds.position, observed.first().appliedLogPosition)
        assertEquals(original.map { it.control?.admission }, observed.map { it.control?.admission })
        assertEquals(Balance(user, quote, Amount(6_800), Amount(3_200)), funds.funds().currentBalance(user, quote))

        funds.blockBatchedOffers = true
        funds.replayBytes(bytes)
        val fallback = funds.replies.takeLast(32)
        assertTrue(fallback.all { it.settlementProgress == null })
        assertEquals(original.map { it.control?.admission }, fallback.map { it.control?.admission })
    }

    @Test
    fun `용량 재시도가 섞인 묶음도 자금 확정 순번과 개별 응답을 한 프레임으로 보낸다`() {
        val retention =
            QueryRetentionConfiguration(
                "admission-progress-capacity",
                mapOf(market.marketId to QueryRetentionLimits(maxEntries = 2)),
            )
        val settings = configuration(inputContractVersion = 2, queryRetention = retention)
        val funds = fixture(TradingServiceRole.FUNDS, settings = settings, results = true)
        val matching = fixture(TradingServiceRole.MATCHING, settings = settings, results = true)
        prepare(funds, openingAmount = 10_000)
        matching.initialize()
        val bytes = admissionBatch(batchAcceptedReplies = true, includeSettlementProgress = true)

        var frames = funds.orderReplyFrames
        funds.replayBytes(bytes)
        val original = funds.replies.takeLast(32)
        assertEquals(1, funds.orderReplyFrames - frames)
        assertEquals(List(2) { "ACCEPTED" } + List(30) { "RETRYABLE_CAPACITY" }, original.map { it.code })
        assertEquals(0L, original.first().settlementProgress?.settledThrough)

        matching.command(SplitOrderDeliveryCommand.Apply(funds.read(1).entries.first()))
        val result = matching.readResult(1).entries.single()
        assertEquals("APPLIED", funds.resultCommand(SplitResultDeliveryCommand.Apply(result)).code)
        frames = funds.orderReplyFrames
        funds.replayBytes(bytes)
        val observed = funds.replies.takeLast(32)
        assertEquals(1, funds.orderReplyFrames - frames)
        assertEquals(1L, observed.first().settlementProgress?.settledThrough)
        assertEquals(original.map { it.code }, observed.map { it.code })
        assertEquals(original.map { it.control?.admission }, observed.map { it.control?.admission })
        assertEquals(Balance(user, quote, Amount(9_800), Amount(200)), funds.funds().currentBalance(user, quote))
    }

    @Test
    fun `접수 묶음의 용량 경계는 단건 32회와 같은 응답과 예약을 남긴다`() {
        val retention =
            QueryRetentionConfiguration(
                "admission-batch-capacity",
                mapOf(market.marketId to QueryRetentionLimits(maxEntries = 2)),
            )
        val settings = configuration(inputContractVersion = 2, queryRetention = retention)
        val batched = fixture(TradingServiceRole.FUNDS, settings = settings)
        val sequential = fixture(TradingServiceRole.FUNDS, settings = settings)
        prepare(batched, openingAmount = 10_000)
        prepare(sequential, openingAmount = 10_000)
        val before = batched.replies.size

        val frames = batched.orderReplyFrames
        batched.replayBytes(admissionBatch(batchAcceptedReplies = true))
        assertEquals(32, batched.orderReplyFrames - frames)
        val individual = (1L..32L).map { sequence -> sequential.command(admit(sequence, 1)) }

        val replies = batched.replies.drop(before)
        assertEquals(List(2) { "ACCEPTED" } + List(30) { "RETRYABLE_CAPACITY" }, replies.map { it.code })
        assertEquals(individual.map { it.code }, replies.map { it.code })
        assertEquals(individual.map { it.control?.admission }, replies.map { it.control?.admission })
        assertEquals(sequential.read(1).entries, batched.read(1).entries)
        assertEquals(
            sequential
                .funds()
                .fundsRecoveryState()
                .financial.inbox,
            batched
                .funds()
                .fundsRecoveryState()
                .financial.inbox,
        )
        assertEquals(Balance(user, quote, Amount(9_800), Amount(200)), batched.funds().currentBalance(user, quote))
        assertEquals(2L, batched.funds().progress().lastAdmissionSequence)
        assertTrue(batched.service.tradingReady)
        assertTrue(batched.failures.isEmpty())
    }

    @Test
    fun `마지막 접수 token이 잘못된 묶음은 앞의 31건도 적용하지 않는다`() {
        val settings = configuration(inputContractVersion = 2)
        val funds = fixture(TradingServiceRole.FUNDS, settings = settings)
        prepare(funds, openingAmount = 10_000)
        val valid = admissionBatch()
        val malformed = valid.copyOf()
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putLong(malformed.size - Long.SIZE_BYTES, 0)
        val before = funds.replies.size

        funds.replayBytes(malformed)

        assertEquals(before, funds.replies.size)
        assertEquals(1L, funds.service.malformedMessages)
        assertEquals(0L, funds.funds().progress().lastAdmissionSequence)
        assertTrue(funds.read(1).entries.isEmpty())
        assertTrue(
            funds
                .funds()
                .fundsRecoveryState()
                .financial.inbox.channels
                .single()
                .entries
                .isEmpty(),
        )
        assertEquals(Balance(user, quote, Amount(10_000), Amount.ZERO), funds.funds().currentBalance(user, quote))
        assertNull(funds.service.failure)

        funds.replayBytes(valid)
        assertEquals(List(32) { "ACCEPTED" }, funds.replies.takeLast(32).map { it.code })
        assertEquals(32L, funds.funds().progress().lastAdmissionSequence)
    }

    @Test
    fun `매칭 역할은 접수 묶음의 각 correlation을 거절하고 매칭 상태를 바꾸지 않는다`() {
        val matching = fixture(TradingServiceRole.MATCHING, settings = configuration(inputContractVersion = 2))
        matching.initialize()
        val before = matching.replies.size

        matching.replayBytes(admissionBatch())

        val replies = matching.replies.drop(before)
        assertEquals((100L..131L).toList(), replies.map { it.correlationId })
        assertEquals(List(32) { "WRONG_ROLE" }, replies.map { it.code })
        assertTrue(replies.all { it.control == null })
        assertEquals(0L, matching.matching().lastEngineSequence(market.marketId))
        assertTrue(matching.matching().restingOrders(market.marketId).isEmpty())
        assertTrue(matching.failures.isEmpty())
    }

    @Test
    fun `매칭 주문 묶음은 공간이 찬 순번에서 멈추고 앞의 두 건만 확인한다`() {
        val settings = configuration(inputContractVersion = 2, maxMatchingResults = 2)
        val source = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(source)
        for (sequence in 1L..3L) assertEquals("ACCEPTED", source.command(admit(sequence, 1)).code)
        val orders = source.read(1).entries
        val target = fixture(TradingServiceRole.MATCHING, results = true, settings = settings)
        target.initialize()

        val gap = target.command(SplitOrderDeliveryCommand.ApplyBatch(orders.drop(1)))
        assertEquals("GAP", gap.code)
        assertEquals(1L, gap.expectedSequence)
        assertNull(gap.ack)

        val partial = target.command(SplitOrderDeliveryCommand.ApplyBatch(orders))
        assertEquals("BUSY", partial.code)
        assertEquals(3L, partial.expectedSequence)
        val applied = assertNotNull(partial.ack)
        assertEquals(2L, applied.through)
        assertEquals(listOf(1L, 2L), target.readResult(1).entries.map { it.resultSequence })
        assertEquals("ACKNOWLEDGED", source.command(SplitOrderDeliveryCommand.RecordAck(applied)).code)
        assertEquals(listOf(3L), source.read(3).entries.map { it.dispatchSequence })

        val completed = source.resultCommand(SplitResultDeliveryCommand.ApplyBatch(target.readResult(1).entries))
        assertEquals(2L, completed.ack?.through)
        assertEquals("ACKNOWLEDGED", target.resultCommand(SplitResultDeliveryCommand.RecordAck(assertNotNull(completed.ack))).code)
        val retry = target.command(SplitOrderDeliveryCommand.ApplyBatch(orders.drop(1)))
        assertEquals("APPLIED", retry.code)
        assertEquals(3L, retry.ack?.through)
        assertEquals(listOf(3L), target.readResult(3).entries.map { it.resultSequence })
        assertEquals(3, target.matching().restingOrders(market.marketId).size)
    }

    @Test
    fun `정산 묶음은 적용한 두 건만 확인하고 전체 재시도에서 세 번째만 새로 적용한다`() {
        val consumerId = "settlement-batch-test"
        val queryRetention =
            QueryRetentionConfiguration(consumerId, mapOf(market.marketId to QueryRetentionLimits(maxEntries = 2)), capabilityVersion = 2)
        val settings = configuration(inputContractVersion = 2, queryRetention = queryRetention)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(funds)
        for (sequence in 1L..2L) assertEquals("ACCEPTED", funds.command(admit(sequence, 1)).code)
        assertEquals(QueryFactsAckStatus.ACKNOWLEDGED, funds.funds().acknowledgeQueryAdmissions(consumerId, 2).status)
        assertEquals("ACCEPTED", funds.command(admit(3, 1)).code)
        val orders = funds.read(1).entries
        val matching = fixture(TradingServiceRole.MATCHING, results = true, settings = settings)
        matching.initialize()
        assertEquals("APPLIED", matching.command(SplitOrderDeliveryCommand.ApplyBatch(orders.take(2))).code)
        val resultStream = settings.matchingConfiguration.resultStream(market.marketId)
        assertEquals(QueryFactsAckStatus.ACKNOWLEDGED, matching.matching().acknowledgeQueryResults(consumerId, resultStream, 2).status)
        assertEquals("APPLIED", matching.command(SplitOrderDeliveryCommand.Apply(orders.last())).code)
        val batch = SplitResultDeliveryCommand.ApplyBatch(matching.readResult(1).entries)

        val partial = funds.resultCommand(batch)
        assertEquals("NOT_READY", partial.code)
        assertEquals(3L, partial.expectedSequence)
        assertEquals(2L, partial.ack?.through)
        assertEquals(2L, funds.funds().querySettlementsProgress(resultStream)?.issued)
        assertEquals(QueryFactsAckStatus.ACKNOWLEDGED, funds.funds().acknowledgeQuerySettlements(consumerId, resultStream, 2).status)

        val retry = funds.resultCommand(batch, timestamp + 1)
        assertEquals("APPLIED", retry.code)
        assertEquals(3L, retry.ack?.through)
        val duplicate = funds.resultCommand(batch, timestamp + 2)
        assertEquals("DUPLICATE", duplicate.code)
        assertEquals(3L, duplicate.ack?.through)
        val receipts = assertNotNull(funds.funds().fundsRecoveryState().results).receipts
        assertEquals(listOf(1L, 2L, 3L), receipts.map { it.result.resultSequence })
        assertEquals(listOf(timestamp, timestamp, timestamp + 1), receipts.map { it.appliedAt.toEpochMilli() })
        assertEquals(Balance(user, quote, Amount(700), Amount(300)), funds.funds().currentBalance(user, quote))
    }

    @Test
    fun `같은 정산 프레임의 두 분개는 별도 순번을 얻고 snapshot 뒤 재생해도 같은 원장을 만든다`() {
        val queryRetention =
            QueryRetentionConfiguration("journal-replay", mapOf(market.marketId to QueryRetentionLimits()), capabilityVersion = 2)
        val settings = configuration(inputContractVersion = 2, queryRetention = queryRetention)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(funds)
        val seller = UserId("seller")
        val opening = OpeningBalance("seller-opening", seller, market.baseAssetId, Amount(3))
        val credit = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        assertEquals("PREPARED", funds.command(control(BoundedTradingCommand.Funding(credit))).code)
        assertEquals("ISSUED", funds.command(control(BoundedTradingCommand.Rotate(seller, 0, 0))).code)
        val sell = OrderIntent(market.marketId, 7, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(3))
        assertEquals("ACCEPTED", funds.command(control(BoundedTradingCommand.Admit(RequestToken(seller, 0, 1, 1), sell))).code)
        assertEquals("ACCEPTED", funds.command(admit(1, 1)).code)
        assertEquals("ACCEPTED", funds.command(admit(2, 2)).code)
        val snapshot = funds.snapshot()
        val snapshotPosition = funds.position
        val before = assertNotNull(funds.funds().ledgerProgress()).issued

        val matching = fixture(TradingServiceRole.MATCHING, results = true, settings = settings)
        matching.initialize()
        assertEquals(3L, matching.command(SplitOrderDeliveryCommand.ApplyBatch(funds.read(1).entries)).ack?.through)
        val batch = SplitResultDeliveryCommand.ApplyBatch(matching.readResult(1).entries)
        assertEquals(3L, funds.resultCommand(batch).ack?.through)
        val ledger = assertNotNull(funds.funds().ledgerProgress())
        assertEquals(before + 2, ledger.issued)
        val firstTrade = assertNotNull(funds.funds().readLedgerBatch(before + 1))
        val secondTrade = assertNotNull(funds.funds().readLedgerBatch(before + 2))
        assertEquals(funds.position, firstTrade.logPosition)
        assertEquals(firstTrade.logPosition, secondTrade.logPosition)
        assertEquals(Balance(seller, quote, Amount(300), Amount(0)), funds.funds().currentBalance(seller, quote))
        assertEquals(Balance(user, quote, Amount(700), Amount(0)), funds.funds().currentBalance(user, quote))

        val restored = fixture(TradingServiceRole.FUNDS, start = false, position = snapshotPosition, results = true, settings = settings)
        restored.service.onStart(restored.cluster, snapshotImage(snapshot))
        restored.replayResult(batch)
        assertTrue(restored.resultReplies.isEmpty())
        assertEquals(ledger, restored.funds().ledgerProgress())
        assertEquals(firstTrade.logPosition, restored.funds().readLedgerBatch(firstTrade.sequence)?.logPosition)
        assertEquals(secondTrade.logPosition, restored.funds().readLedgerBatch(secondTrade.sequence)?.logPosition)
        val liveAccounts = assertNotNull(funds.funds().recoveryAccounts(0, 8))
        val restoredAccounts = assertNotNull(restored.funds().recoveryAccounts(0, 8))
        assertEquals(liveAccounts.balances.toSet(), restoredAccounts.balances.toSet())
        assertEquals(liveAccounts.reservations, restoredAccounts.reservations)

        restored.role(Cluster.Role.LEADER)
        assertEquals("DUPLICATE", restored.resultCommand(batch, timestamp + 1).code)
        assertEquals(ledger, restored.funds().ledgerProgress())
    }

    @Test
    fun `압축 FOK 정산은 snapshot 뒤 재생해도 64건의 원장을 복원하고 중복 적용하지 않는다`() {
        val queryRetention =
            QueryRetentionConfiguration("fok-compact-replay", mapOf(market.marketId to QueryRetentionLimits()), capabilityVersion = 2)
        val settings = configuration(inputContractVersion = 2, queryRetention = queryRetention, compactResultBatchEnabled = true)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        val matching = fixture(TradingServiceRole.MATCHING, results = true, settings = settings)
        prepare(funds, openingAmount = 10_000)
        matching.initialize()
        val seller = UserId("seller")
        val opening = OpeningBalance("seller-opening", seller, market.baseAssetId, Amount(64))
        val credit = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        assertEquals("PREPARED", funds.command(control(BoundedTradingCommand.Funding(credit))).code)
        assertEquals("ISSUED", funds.command(control(BoundedTradingCommand.Rotate(seller, 0, 0))).code)
        val sell = OrderIntent(market.marketId, 7, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(64))
        assertEquals("ACCEPTED", funds.command(control(BoundedTradingCommand.Admit(RequestToken(seller, 0, 1, 1), sell))).code)
        val maker = funds.read(1).entries.single()
        assertEquals(1L, matching.command(SplitOrderDeliveryCommand.Apply(maker)).ack?.through)
        assertEquals(1L, funds.resultCommand(SplitResultDeliveryCommand.Apply(matching.readResult(1).entries.single())).ack?.through)

        for (sequence in 1L..64L) assertEquals("ACCEPTED", funds.command(admit(sequence, 1, TimeInForce.FOK)).code)
        val snapshot = funds.snapshot()
        val snapshotPosition = funds.position
        val before = assertNotNull(funds.funds().ledgerProgress()).issued
        assertEquals(65L, matching.command(SplitOrderDeliveryCommand.ApplyBatch(funds.read(2).entries)).ack?.through)
        val results = (2L..65L step 8).flatMap { matching.readResult(it).entries }
        assertEquals((2L..65L).toList(), results.map { it.resultSequence })
        val codec = SplitResultDeliveryCodec(2)
        val frame = assertNotNull(codec.tryEncodeCompactBatch(100, results, SplitResultDeliveryCodec.MAX_MESSAGE_BYTES))

        funds.replayBytes(frame)

        assertEquals("APPLIED", funds.resultReplies.last().code)
        assertEquals(
            65L,
            funds.resultReplies
                .last()
                .ack
                ?.through,
        )
        val ledger = assertNotNull(funds.funds().ledgerProgress())
        assertEquals(before + 64, ledger.issued)
        val buyerBalance = Balance(user, quote, Amount(3_600), Amount.ZERO)
        val sellerBalance = Balance(seller, quote, Amount(6_400), Amount.ZERO)
        assertEquals(buyerBalance, funds.funds().currentBalance(user, quote))
        assertEquals(sellerBalance, funds.funds().currentBalance(seller, quote))

        val restored = fixture(TradingServiceRole.FUNDS, start = false, position = snapshotPosition, results = true, settings = settings)
        restored.service.onStart(restored.cluster, snapshotImage(snapshot))
        restored.replayBytes(frame)
        assertTrue(restored.resultReplies.isEmpty())
        val resultStream = settings.matchingConfiguration.resultStream(market.marketId)
        assertEquals(65L, restored.funds().matchingSettlementAck(resultStream)?.through)
        assertEquals(ledger, restored.funds().ledgerProgress())
        for (sequence in before + 1..ledger.issued) {
            val liveBatch = assertNotNull(funds.funds().readLedgerBatch(sequence))
            val replayedBatch = assertNotNull(restored.funds().readLedgerBatch(sequence))
            assertEquals(funds.position, replayedBatch.logPosition)
            assertEquals(
                liveBatch.digestAfter(FundsLedgerBatch.GENESIS_DIGEST),
                replayedBatch.digestAfter(FundsLedgerBatch.GENESIS_DIGEST),
            )
        }

        restored.role(Cluster.Role.LEADER)
        restored.replayBytes(frame)
        assertEquals("DUPLICATE", restored.resultReplies.last().code)
        assertEquals(
            65L,
            restored.resultReplies
                .last()
                .ack
                ?.through,
        )
        assertEquals(ledger, restored.funds().ledgerProgress())
        assertEquals(buyerBalance, restored.funds().currentBalance(user, quote))
        assertEquals(sellerBalance, restored.funds().currentBalance(seller, quote))
        assertTrue(funds.failures.isEmpty() && restored.failures.isEmpty())
    }

    @Test
    fun `자금 callback은 예약과 전달만 기록하고 적용 ACK는 payload만 회수한다`() {
        val source = fixture(TradingServiceRole.FUNDS)
        assertNull(source.service.activeGeneration())
        assertEquals("NOT_READY", source.command(control(BoundedTradingCommand.Rotate(user, 0, 0))).code)
        prepare(source)
        assertEquals("ACCEPTED", source.command(admit(1, 6)).code)

        assertEquals(Balance(user, quote, Amount(400), Amount(600)), source.funds().currentBalance(user, quote))
        val first = source.read(1).entries.single()
        val saved = source.funds().fundsRecoveryState()
        assertEquals(1, saved.dispatch.dispatchEntries)
        assertEquals(1, saved.financial.liveOrders.size)
        assertEquals(
            0L,
            saved.financial.markets
                .single()
                .executedThrough,
        )
        assertTrue(assertNotNull(saved.results).receipts.isEmpty())
        assertNull(SplitServiceInspection.matching(source.service))

        val ack = FundsMatchingAppliedAck(first.stream, 1, first.context)
        val recorded = source.command(SplitOrderDeliveryCommand.RecordAck(ack))
        assertEquals("ACKNOWLEDGED", recorded.code)
        assertEquals(1L, recorded.ack?.through)
        assertEquals("PRUNED", source.read(1).status.name)
        assertEquals(
            0,
            source
                .funds()
                .fundsRecoveryState()
                .dispatch.dispatchEntries,
        )
        assertEquals(
            1,
            source
                .funds()
                .fundsRecoveryState()
                .financial.liveOrders.size,
        )
        assertEquals(Balance(user, quote, Amount(400), Amount(600)), source.funds().currentBalance(user, quote))
        assertEquals("ACKNOWLEDGED", source.command(SplitOrderDeliveryCommand.RecordAck(ack)).code)
        assertEquals("FUTURE_ACK", source.command(SplitOrderDeliveryCommand.RecordAck(ack.copy(through = 2))).code)
        assertEquals(1L, source.read(2).matchingAppliedThrough)
        assertTrue(source.failures.isEmpty())
    }

    @Test
    fun `매칭 callback은 순서와 중복을 판정하고 전체 결과를 원격 응답에 넣지 않는다`() {
        val source = fixture(TradingServiceRole.FUNDS)
        prepare(source)
        source.command(admit(1, 6))
        source.command(admit(2, 2))
        val inputs = source.read(1).entries
        val target = fixture(TradingServiceRole.MATCHING)
        assertEquals("NOT_READY", target.command(SplitOrderDeliveryCommand.Apply(inputs.first())).code)
        target.initialize()
        val gap = target.command(SplitOrderDeliveryCommand.Apply(inputs[1]))
        assertEquals("GAP", gap.code)
        assertEquals(1L, gap.expectedSequence)
        assertNull(gap.ack)
        assertEquals(0L, target.matching().lastEngineSequence(market.marketId))

        val applied = target.command(SplitOrderDeliveryCommand.Apply(inputs.first()))
        assertEquals("APPLIED", applied.code)
        assertEquals(1L, applied.ack?.through)
        assertNull(applied.control)
        assertTrue(codec.encodeReply(applied).size < 1024)
        assertEquals("DUPLICATE", target.command(SplitOrderDeliveryCommand.Apply(inputs.first())).code)
        val conflict = inputs.first().copy(order = inputs.first().order.copy(quantity = Quantity(7)))
        assertEquals("CONTENT_CONFLICT", target.command(SplitOrderDeliveryCommand.Apply(conflict)).code)
        assertEquals(1L, target.matching().lastEngineSequence(market.marketId))
        assertEquals(1, target.matching().restingOrders(market.marketId).size)
        assertEquals(1, target.matching().recoveryState().resultEntries)
        assertEquals("APPLIED", target.command(SplitOrderDeliveryCommand.Apply(inputs[1])).code)
        assertEquals(2, target.matching().recoveryState().resultEntries)
        assertNull(SplitServiceInspection.funds(target.service))
    }

    @Test
    fun `조회는 서비스 유휴 작업에서만 완료하고 큐와 리더 세대를 제한한다`() {
        val source = fixture(TradingServiceRole.FUNDS)
        prepare(source)
        source.command(admit(1, 6))
        val generation = assertNotNull(source.service.activeGeneration())
        val waiting = List(16) { source.service.readDispatch(generation, stream, 1, 1, 4096) }
        assertTrue(waiting.none { it.isDone })
        val overflow = source.service.readDispatch(generation, stream, 1, 1, 4096)
        assertFailsWith<CompletionException> { overflow.join() }
        source.role(Cluster.Role.FOLLOWER)
        assertNull(source.service.activeGeneration())
        waiting.forEach { assertFailsWith<CompletionException> { it.join() } }
        source.role(Cluster.Role.LEADER)
        val current = assertNotNull(source.service.activeGeneration())
        assertTrue(current > generation)
        assertFailsWith<CompletionException> { source.service.readDispatch(generation, stream, 1, 1, 4096).join() }
        assertFailsWith<CompletionException> { source.service.readDispatch(current, stream, 1, 65, 4096).join() }
        val tooSmall = source.service.readDispatch(current, stream, 1, 1, 1)
        assertEquals(1, source.service.doBackgroundWork(0))
        assertEquals(FundsDispatchReadStatus.BATCH_TOO_SMALL, tooSmall.join().status)
        assertTrue(tooSmall.join().requiredBytes > 1)
        assertEquals(
            1,
            source
                .funds()
                .fundsRecoveryState()
                .dispatch.dispatchEntries,
        )
        assertEquals(Balance(user, quote, Amount(400), Amount(600)), source.funds().currentBalance(user, quote))
        val pending = source.service.readDispatch(current, stream, 1, 1, 4096)
        source.service.onTerminate(source.cluster)
        assertFailsWith<CompletionException> { pending.join() }
        assertNull(source.service.activeGeneration())
    }

    @Test
    fun `snapshot 중에는 전송 세대와 재진입 조회를 막고 완료 뒤 새 세대를 만든다`() {
        val source = fixture(TradingServiceRole.FUNDS)
        prepare(source)
        source.command(admit(1, 6))
        val generation = assertNotNull(source.service.activeGeneration())
        val pending = source.service.readDispatch(generation, stream, 1, 1, 4096)
        val recording =
            source.snapshot {
                assertNull(source.service.activeGeneration())
                assertEquals(0, source.service.doBackgroundWork(0))
                assertFailsWith<CompletionException> { pending.join() }
            }
        assertTrue(recording.isNotEmpty())
        assertTrue(assertNotNull(source.service.activeGeneration()) > generation)
        assertEquals(1, source.read(1).entries.size)
    }

    @Test
    fun `자금 snapshot과 ACK tail 재생은 보유 예약과 회수 경계를 복원한다`() {
        val original = fixture(TradingServiceRole.FUNDS)
        prepare(original)
        original.command(admit(1, 6))
        val input = original.read(1).entries.single()
        val snapshot = original.snapshot()
        val restored = fixture(TradingServiceRole.FUNDS, start = false, position = original.position)
        restored.service.onStart(restored.cluster, snapshotImage(snapshot))
        assertTrue(restored.service.tradingReady)
        assertNull(restored.service.activeGeneration(), "onStart의 snapshot 복원은 재생 완료나 송신 자격이 아니다")
        val ack = SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(input.stream, 1, input.context))
        restored.replay(ack)
        assertTrue(restored.replies.isEmpty())
        assertEquals(
            0,
            restored
                .funds()
                .fundsRecoveryState()
                .dispatch.dispatchEntries,
        )
        assertEquals(Balance(user, quote, Amount(400), Amount(600)), restored.funds().currentBalance(user, quote))
        assertEquals(
            0L,
            restored
                .funds()
                .progress()
                .markets
                .single()
                .executedThrough,
        )
        restored.role(Cluster.Role.LEADER)
        assertEquals(1L, restored.read(1).matchingAppliedThrough)
        val afterAck = restored.snapshot()
        val restoredAfterAck = fixture(TradingServiceRole.FUNDS, start = false, position = restored.position)
        restoredAfterAck.service.onStart(restoredAfterAck.cluster, snapshotImage(afterAck))
        assertEquals(
            0,
            restoredAfterAck
                .funds()
                .fundsRecoveryState()
                .dispatch.dispatchEntries,
        )
        assertEquals(
            1,
            restoredAfterAck
                .funds()
                .fundsRecoveryState()
                .financial.liveOrders.size,
        )
        assertEquals(Balance(user, quote, Amount(400), Amount(600)), restoredAfterAck.funds().currentBalance(user, quote))
    }

    @Test
    fun `취소 응답을 복원한 자금 callback은 다음 snapshot과 재기동에도 최초 응답과 경계를 보존한다`() {
        val seed = fixture(TradingServiceRole.FUNDS)
        prepare(seed)
        assertEquals("ACCEPTED", seed.command(admit(1, 3)).code)
        val original = seed.funds().fundsRecoveryState()
        val financial = original.financial
        val channel = financial.inbox.channels.single()
        val target =
            assertNotNull(
                channel.entries
                    .single()
                    .receipt.orderId,
            )
        val intent = CancelIntent(market.marketId, target, 7)
        val accepted = CancelReceipt(CancelCode.ACCEPTED, "C2" + "a".repeat(38), target, 41)
        val rejected = CancelReceipt(CancelCode.REJECTED, reason = "NOT_OWNER")
        // 자연 취소 ingress 대신 시험 복구 값의 inbox만 바꾼다. 금융·전달 관계는 실제 접수 결과다.
        val inbox =
            TradingInboxSnapshot(
                listOf(
                    channel.copy(
                        epoch = 3,
                        processedThrough = 3,
                        cancelEntries =
                            listOf(
                                TradingCancelInboxEntrySnapshot(2, intent, accepted),
                                TradingCancelInboxEntrySnapshot(3, intent, rejected),
                            ),
                    ),
                    TradingInboxChannelSnapshot(user, 1, 4, 2, 2, emptyList()),
                ),
            )
        val seeded =
            FundsRoleRecoveryState(
                original.configuration,
                BoundedFundingRecoveryState(
                    financial.manifest,
                    financial.lifecycle,
                    financial.balances,
                    financial.feeRevenueByAsset,
                    financial.usedBalances,
                    financial.preparations,
                    financial.accounts,
                    financial.liveOrders,
                    financial.markets,
                    inbox,
                    financial.lastAdmissionSequence,
                    financial.lastPreparationSequence,
                    financial.preparationCanonicalBytes,
                    financial.incident,
                ),
                original.dispatch,
                original.assetTotals,
                original.results,
            )
        val initialBytes =
            ByteArrayOutputStream().also { FundsRoleSnapshotCodec().write(seeded, seed.position, it) }.toByteArray()
        val first = fixture(TradingServiceRole.FUNDS, start = false, position = seed.position)
        first.service.onStart(first.cluster, snapshotImage(listOf(initialBytes)))
        assertTrue(first.service.tradingReady)
        val recording = first.snapshot()
        val second = fixture(TradingServiceRole.FUNDS, start = false, position = first.position)
        second.service.onStart(second.cluster, snapshotImage(recording))
        assertTrue(second.service.tradingReady)
        val after = second.funds().fundsRecoveryState()
        assertEquals(inbox, after.financial.inbox)
        assertEquals(Balance(user, quote, Amount(700), Amount(300)), second.funds().currentBalance(user, quote))
        assertEquals(financial.balances, after.financial.balances)
        assertEquals(financial.liveOrders, after.financial.liveOrders)
        assertEquals(financial.markets, after.financial.markets)
        assertEquals(financial.feeRevenueByAsset, after.financial.feeRevenueByAsset)
        assertEquals(original.dispatch, after.dispatch)
        assertEquals(original.assetTotals, after.assetTotals)
        assertEquals(original.results!!.streams, after.results!!.streams)
        assertTrue(after.results!!.receipts.isEmpty())
        // 복원된 기록의 순수 조회만 실행하며 실제 취소나 반환을 시작하지 않는다.
        val recovered = TradingRequestInbox(financial.manifest.limits).apply { restore(after.financial.inbox) }
        val token = RequestToken(user, 0, 3, 2)
        assertEquals(CancelInboxLookup.Repeated(accepted), recovered.lookupCancel(token, intent))
        assertEquals(CancelInboxLookup.Repeated(rejected), recovered.lookupCancel(token.copy(sequence = 3), intent))
        assertEquals(
            CancelInboxLookup.Rejected(InboxRejection.REQUEST_CONTENT_CONFLICT),
            recovered.lookupCancel(token, intent.copy(expectedConfigurationVersion = 8)),
        )
        assertEquals(CancelInboxLookup.Rejected(InboxRejection.FENCED_EPOCH), recovered.lookupCancel(token.copy(epoch = 2), intent))
        assertEquals(CancelInboxLookup.Rejected(InboxRejection.UNISSUED_EPOCH), recovered.lookupCancel(token.copy(epoch = 4), intent))
        assertEquals(
            CancelInboxLookup.Rejected(InboxRejection.RETIRED_UNAVAILABLE),
            recovered.lookupCancel(RequestToken(user, 1, 4, 2), intent),
        )
        assertEquals(inbox, recovered.snapshot())
        assertTrue(first.failures.isEmpty() && second.failures.isEmpty())
    }

    @Test
    fun `매칭 snapshot과 입력 tail 재생 뒤 같은 원본은 추가 매칭하지 않는다`() {
        val source = fixture(TradingServiceRole.FUNDS)
        prepare(source)
        source.command(admit(1, 6))
        source.command(admit(2, 2))
        val inputs = source.read(1).entries
        val target = fixture(TradingServiceRole.MATCHING)
        target.initialize()
        target.command(SplitOrderDeliveryCommand.Apply(inputs[0]))
        val recording = target.snapshot()
        val restored = fixture(TradingServiceRole.MATCHING, start = false, position = target.position)
        restored.service.onStart(restored.cluster, snapshotImage(recording))
        restored.replay(SplitOrderDeliveryCommand.Apply(inputs[1]))
        assertTrue(restored.replies.isEmpty())
        restored.role(Cluster.Role.LEADER)
        inputs.forEach { assertEquals("DUPLICATE", restored.command(SplitOrderDeliveryCommand.Apply(it)).code) }
        assertEquals(2, restored.matching().restingOrders(market.marketId).size)
        assertEquals(2L, restored.matching().lastEngineSequence(market.marketId))
        assertEquals(2, restored.matching().recoveryState().resultEntries)
        assertEquals(
            2L,
            restored
                .matching()
                .recoveryState()
                .streams
                .single()
                .appliedThrough,
        )
    }

    @Test
    fun `설정 충돌 잘못된 역할과 잘린 wire는 업무 효과나 성공 응답을 만들지 않는다`() {
        val source = fixture(TradingServiceRole.FUNDS)
        assertEquals("DESCRIBED", source.command(SplitOrderDeliveryCommand.DescribePeer).code)
        assertEquals("UNINITIALIZED", source.replies.last().lifecycle)
        assertEquals("TOPOLOGY_CONFLICT", source.command(SplitOrderDeliveryCommand.InitializeRole("f".repeat(64))).code)
        assertFalse(source.service.tradingReady)
        source.initialize()
        assertEquals("ALREADY_INITIALIZED", source.command(SplitOrderDeliveryCommand.InitializeRole(configuration.topologySha256)).code)
        val replies = source.replies.size
        source.service.onSessionMessage(source.session, timestamp, UnsafeBuffer(ByteArray(8)), 0, 8, Header(0, 0))
        assertEquals(replies, source.replies.size)
        assertEquals(1L, source.service.malformedMessages)
        assertEquals(0L, source.funds().progress().lastAdmissionSequence)
        val target = fixture(TradingServiceRole.MATCHING)
        assertEquals("WRONG_ROLE", target.command(control(BoundedTradingCommand.Progress)).code)
        assertEquals("WRONG_ROLE", target.command(control(BoundedTradingCommand.Rotate(user, 0, 0))).code)
        assertFalse(target.service.tradingReady)
    }

    @Test
    fun `외부 복구는 GTD 만료를 자금 명령 없이 결과와 정산 위치에 포함한다`(
        @TempDir root: Path,
    ) {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val funds = SplitArchiveProjection(TradingServiceRole.FUNDS, settings, captureRecoveryFacts = true)
        val matching = SplitArchiveProjection(TradingServiceRole.MATCHING, settings)
        val fundsFrames = mutableListOf<RecordedApplicationFrame>()
        val matchingFrames = mutableListOf<RecordedApplicationFrame>()
        val orders = SplitOrderDeliveryCodec(2)
        val results = SplitResultDeliveryCodec(2)
        val deadline = timestamp + 10_000

        fun append(
            projection: SplitArchiveProjection,
            frames: MutableList<RecordedApplicationFrame>,
            bytes: ByteArray,
            at: Long = timestamp,
        ): ArchiveProjectionFacts {
            val frame = RecordedApplicationFrame(bytes, 64L * (frames.size + 1), 0, 1, at)
            frames.add(frame)
            return projection.apply(frame)
        }

        val initialize = orders.encode(1, SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256))
        append(funds, fundsFrames, initialize)
        append(matching, matchingFrames, initialize)
        val opening = OpeningBalance("expiry-external-opening", user, quote, Amount(1_000))
        val funding = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        append(funds, fundsFrames, orders.encode(2, control(BoundedTradingCommand.Funding(funding))))
        append(funds, fundsFrames, orders.encode(3, control(BoundedTradingCommand.Rotate(user, 0, 0))))
        val intent =
            OrderIntent(
                market.marketId,
                7,
                Side.BUY,
                OrderType.LIMIT,
                TimeInForce.GTD,
                Price(100),
                Quantity(3),
                expiresAtEpochMillis = deadline,
            )
        val admission = BoundedTradingCommand.Admit(RequestToken(user, 0, 1, 1), intent)
        val first = append(funds, fundsFrames, orders.encode(4, control(admission))).admissions.single()
        val booked = append(matching, matchingFrames, orders.encode(5, SplitOrderDeliveryCommand.Apply(first))).matching.single()
        append(funds, fundsFrames, results.encode(6, SplitResultDeliveryCommand.Apply(booked)))

        // Backup supplies decoded application frames. The real writer performs replay, proof comparison and disk publication.
        fun backup(
            name: String,
            lineage: ClusterLineage,
            clusterId: Int,
            frames: List<RecordedApplicationFrame>,
        ): RemoteAeronBackup {
            val source = mock(RemoteAeronBackup::class.java)
            val backupSettings =
                RemoteAeronBackupSettings(root.resolve(name), settings.topology.fundsManifest, "test", clusterId = clusterId)
            `when`(source.settings).thenReturn(backupSettings)
            `when`(source.sourceRunId()).thenReturn(name)
            `when`(source.verifiedRoleProof()).thenAnswer {
                val proofBytes = remoteTestProof(lineage, 1, frames.last().position, "a".repeat(64))
                RemotePrefixProof.decode(proofBytes).copy(clusterId = clusterId, genesisChain = true)
            }
            val proofForStubbing = requireNotNull(source.verifiedRoleProof())
            val stubbing =
                doAnswer { call ->
                    val proof = call.getArgument<RemotePrefixProof>(0)
                    val from = call.getArgument<Long>(1)
                    val accept = call.getArgument<(RecordedApplicationFrame) -> Unit>(2)
                    frames.filter { it.position in (from + 1)..proof.recoverableThrough }.forEach(accept)
                    null
                }.`when`(source)
            any(RemotePrefixProof::class.java)
            anyLong()
            any<(RecordedApplicationFrame) -> Unit>()
            stubbing.replayApplicationFrames(proofForStubbing, 0) {}
            return source
        }

        val fundsBackup = backup("funds", settings.fundsLineage, 97, fundsFrames)
        val matchingBackup = backup("matching", settings.matchingLineage, 98, matchingFrames)
        SplitRemoteRecoveryWriter(root, fundsBackup, matchingBackup, settings).use { writer ->
            val before = assertNotNull(writer.certify())
            assertEquals(SplitRemoteRecoveryProgress(admissions = 1, results = 1, settlements = 1, ledger = 2), before.progress)

            val expired =
                append(matching, matchingFrames, results.encode(7, SplitResultDeliveryCommand.ExpireDue), deadline)
                    .matching
                    .single()
            assertEquals(MatchingOutcome.EXPIRED, expired.outcome)
            assertNull(expired.dispatchedInput)
            val applyExpiry = results.encode(8, SplitResultDeliveryCommand.Apply(expired))
            val expiredFunds = append(funds, fundsFrames, applyExpiry, deadline)
            assertEquals(expired, expiredFunds.appliedResults.single())
            assertTrue(append(funds, fundsFrames, applyExpiry, deadline).ledger.isEmpty())
            val ack = MatchingFundsSettledAck(expired.stream, expired.resultSequence, first.context)
            append(matching, matchingFrames, results.encode(9, SplitResultDeliveryCommand.RecordAck(ack)), deadline)
            val afterExpiry = assertNotNull(writer.certify())
            assertEquals(SplitRemoteRecoveryProgress(admissions = 1, results = 2, settlements = 2, ledger = 3), afterExpiry.progress)

            val second = append(funds, fundsFrames, orders.encode(10, admit(2, 1)), deadline).admissions.single()
            val next =
                append(matching, matchingFrames, orders.encode(11, SplitOrderDeliveryCommand.Apply(second)), deadline)
                    .matching
                    .single()
            assertEquals(2L, second.dispatchSequence)
            assertEquals(3L, next.resultSequence)
            append(funds, fundsFrames, results.encode(12, SplitResultDeliveryCommand.Apply(next)), deadline)
            val final = assertNotNull(writer.certify())
            assertEquals(SplitRemoteRecoveryProgress(admissions = 2, results = 3, settlements = 3, ledger = 4), final.progress)
            assertEquals(final, SplitRemoteRecoveryFiles.read(root))
        }
    }

    @Test
    fun `원장만 재생해도 정산 묶음의 분개와 수수료가 같고 재시도 때 중복되지 않는다`() {
        val settings =
            configuration(
                inputContractVersion = 2,
                archiveQueryEnabled = true,
                feeRates = MakerTakerFeeRates(FeeRate(10_000), FeeRate(20_000)),
            )
        val funds = SplitArchiveProjection(TradingServiceRole.FUNDS, settings)
        val ledgerOnly = SplitArchiveProjection(TradingServiceRole.FUNDS, settings, captureOrderQueryFacts = false)
        val fundsFrames = mutableListOf<RecordedApplicationFrame>()
        val matching = SplitArchiveProjection(TradingServiceRole.MATCHING, settings)
        val orders = SplitOrderDeliveryCodec(2)
        val results = SplitResultDeliveryCodec(2)
        var position = 0L

        fun replay(
            projection: SplitArchiveProjection,
            bytes: ByteArray,
        ): ArchiveProjectionFacts {
            position += 64L
            val frame = RecordedApplicationFrame(bytes, position, 0, 1, timestamp)
            val projected = projection.apply(frame)
            if (projection === funds) {
                fundsFrames.add(frame)
                val ledger = ledgerOnly.applyLedger(frame)
                assertEquals(projected.ledger.size, ledger.size)
                for ((expected, actual) in projected.ledger.zip(ledger)) {
                    assertContentEquals(FundsLedgerBatchCodec.encode(expected), FundsLedgerBatchCodec.encode(actual))
                }
            }
            return projected
        }

        val initialize = orders.encode(1, SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256))
        replay(funds, initialize)
        replay(matching, initialize)
        val seller = UserId("seller")
        val buyerOpening = OpeningBalance("batch-buyer", user, quote, Amount(1_000))
        val sellerOpening = OpeningBalance("batch-seller", seller, market.baseAssetId, Amount(3))
        val buyerFunding = DevelopmentBalanceCommandPayload(buyerOpening, "unused-legacy-id", Instant.EPOCH)
        val sellerFunding = DevelopmentBalanceCommandPayload(sellerOpening, "unused-legacy-id", Instant.EPOCH)
        replay(funds, orders.encode(2, control(BoundedTradingCommand.Funding(buyerFunding))))
        replay(funds, orders.encode(3, control(BoundedTradingCommand.Funding(sellerFunding))))
        replay(funds, orders.encode(4, control(BoundedTradingCommand.Rotate(user, 0, 0))))
        replay(funds, orders.encode(5, control(BoundedTradingCommand.Rotate(seller, 0, 0))))
        val sell = OrderIntent(market.marketId, 7, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(3))
        val sellAdmission = control(BoundedTradingCommand.Admit(RequestToken(seller, 0, 1, 1), sell))
        val entries =
            listOf(
                replay(funds, orders.encode(6, sellAdmission)).admissions.single(),
                replay(funds, orders.encode(7, admit(1, 1))).admissions.single(),
                replay(funds, orders.encode(8, admit(2, 2))).admissions.single(),
            )
        val matched = replay(matching, orders.encode(9, SplitOrderDeliveryCommand.ApplyBatch(entries))).matching

        val resultFrame = results.encode(10, SplitResultDeliveryCommand.ApplyBatch(matched))
        val replayed = replay(funds, resultFrame)

        assertEquals(listOf(1L, 2L, 3L), replayed.settlements.map { it.fact.resultSequence })
        assertEquals(listOf(5L, 6L, 7L), replayed.settlements.map { it.ledgerThrough })
        assertEquals(listOf(6L, 7L), replayed.ledger.map { it.sequence })
        assertEquals(listOf(position, position), replayed.ledger.map { it.logPosition })
        assertEquals(
            replayed.settlements.flatMap { settlement -> settlement.fact.fills.map { it.transaction } },
            replayed.ledger.flatMap { it.transactions },
        )
        assertEquals(listOf(Amount(1), Amount(2)), replayed.settlements.flatMap { it.fact.fills }.map { it.makerFee })
        assertEquals(listOf(Amount(2), Amount(4)), replayed.settlements.flatMap { it.fact.fills }.map { it.takerFee })
        val checkpoint = fundsFrames.last()
        val restarted = SplitArchiveProjection(TradingServiceRole.FUNDS, settings, captureOrderQueryFacts = false)
        assertEquals((1L..7L).toList(), fundsFrames.flatMap(restarted::applyLedger).map { it.sequence })
        assertFailsWith<IllegalStateException> { restarted.applyLedger(checkpoint) }
        assertTrue(replay(funds, resultFrame).ledger.isEmpty())
        assertTrue(restarted.applyLedger(fundsFrames.last()).isEmpty())
        assertEquals(funds.recoveryState(0), ledgerOnly.recoveryState(0))
        assertEquals(funds.recoveryState(0), restarted.recoveryState(0))
    }

    @Test
    fun `잘못된 업무 메시지 뒤의 확정 접수도 Archive에서 재생한다`() {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val live = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, settings)
        val archiveCodec = SplitOrderDeliveryCodec(2)

        fun apply(bytes: ByteArray): ArchiveProjectionFacts {
            live.position += 64
            live.service.onSessionMessage(live.session, timestamp, UnsafeBuffer(bytes), 0, bytes.size, Header(0, 0))
            return projection.apply(RecordedApplicationFrame(bytes, live.position, 0, 1, timestamp))
        }

        apply(archiveCodec.encode(1, SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256)))
        val opening = OpeningBalance("archive-opening", user, quote, Amount(1_000))
        val funding = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        val opened = apply(archiveCodec.encode(2, control(BoundedTradingCommand.Funding(funding))))
        assertEquals(1L, opened.ledger.single().sequence)

        val malformed = apply(ByteArray(8))
        assertEquals(1L, live.service.malformedMessages)
        assertTrue(malformed.admissions.isEmpty() && malformed.ledger.isEmpty())

        apply(archiveCodec.encode(3, control(BoundedTradingCommand.Rotate(user, 0, 0))))
        val accepted = apply(archiveCodec.encode(4, admit(1, 3)))
        assertEquals("ACCEPTED", live.replies.last().code)
        assertEquals(Balance(user, quote, Amount(700), Amount(300)), live.funds().currentBalance(user, quote))
        assertEquals(1L, accepted.admissions.single().admissionSequence)
        val ledger = accepted.ledger.single()
        assertEquals(2L, ledger.sequence)
        assertEquals(live.position, ledger.logPosition)
        val postings = ledger.transactions.single().postings
        assertEquals(300L, postings.last().amount.value)
        assertTrue(projection.isReady)
    }

    @ParameterizedTest
    @EnumSource(value = TimeInForce::class, names = ["GTC", "FOK"])
    fun `Archive 재생은 접수 묶음의 32개 최초 접수와 원장을 복원하고 전체 중복을 다시 기록하지 않는다`(timeInForce: TimeInForce) {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val live = fixture(TradingServiceRole.FUNDS, settings = settings)
        val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, settings)
        val archiveCodec = SplitOrderDeliveryCodec(2)

        fun apply(bytes: ByteArray): ArchiveProjectionFacts {
            live.replayBytes(bytes)
            return projection.apply(RecordedApplicationFrame(bytes, live.position, 0, 1, timestamp))
        }

        apply(archiveCodec.encode(1, SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256)))
        val opening = OpeningBalance("batch-archive-opening", user, quote, Amount(10_000))
        val funding = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        apply(archiveCodec.encode(2, control(BoundedTradingCommand.Funding(funding))))
        apply(archiveCodec.encode(3, control(BoundedTradingCommand.Rotate(user, 0, 0))))
        val bytes = admissionBatch(timeInForce = timeInForce)

        val replayed = apply(bytes)

        val receipts = live.replies.takeLast(32).map { assertNotNull(assertNotNull(it.control).admission) }
        assertEquals(live.read(1).entries, replayed.admissions)
        assertEquals(List(32) { timeInForce }, replayed.admissions.map { it.order.timeInForce })
        assertEquals(receipts.map { it.orderId }, replayed.admissions.map { it.order.orderId })
        assertEquals(receipts.map { it.admissionSequence }, replayed.admissions.map { it.admissionSequence })
        assertEquals(receipts.map { it.marketAdmissionSequence }, replayed.admissions.map { it.marketAdmissionSequence })
        assertEquals((2L..33L).toList(), replayed.ledger.map { it.sequence })
        assertEquals(setOf(live.position), replayed.ledger.map { it.logPosition }.toSet())
        assertEquals(33L, projection.recoveryLedger().issued)
        assertTrue(projection.isReady)

        val duplicate = apply(bytes)

        assertEquals(receipts, live.replies.takeLast(32).map { assertNotNull(it.control).admission })
        assertTrue(duplicate.admissions.isEmpty())
        assertTrue(duplicate.ledger.isEmpty())
        assertEquals(33L, projection.recoveryLedger().issued)
        assertEquals(Balance(user, quote, Amount(6_800), Amount(3_200)), live.funds().currentBalance(user, quote))
        assertTrue(live.failures.isEmpty())
    }

    @Test
    fun `Archive 재생으로 64개 예약을 복원하고 두 응답 묶음을 잃어도 같은 토큰은 중복 예약하지 않는다`() {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true, compactGtcAdmission64Enabled = true)
        val live = fixture(TradingServiceRole.FUNDS, settings = settings, results = true)
        val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, settings)
        val archiveCodec = SplitOrderDeliveryCodec(2)
        val encoder = SplitOrderDeliveryCodec(2, sharedAdmissionRequests = true)

        fun apply(bytes: ByteArray): ArchiveProjectionFacts {
            live.replayBytes(bytes)
            return projection.apply(RecordedApplicationFrame(bytes, live.position, 0, 1, timestamp))
        }

        apply(archiveCodec.encode(1, SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256)))
        val opening = OpeningBalance("wide-batch-archive-opening", user, quote, Amount(30_000))
        val funding = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        apply(archiveCodec.encode(2, control(BoundedTradingCommand.Funding(funding))))
        apply(archiveCodec.encode(3, control(BoundedTradingCommand.Rotate(user, 0, 0))))
        val orders = (1L..64L).map { sequence -> admit(sequence, 3) }
        val bytes =
            assertNotNull(
                encoder.encodeSharedAdmissionBatch(100, orders, 1_344, true, true, allowCompactGtc64 = true),
            )
        val malformed = bytes.copyOf().also { it[it.lastIndex] = 0 }
        val rejected = apply(malformed)
        assertEquals(1L, live.service.malformedMessages)
        assertTrue(rejected.admissions.isEmpty() && rejected.ledger.isEmpty())
        val firstFrame = live.orderReplyFrames
        val applied = apply(bytes)
        assertEquals(2, live.orderReplyFrames - firstFrame)
        val receipts = live.replies.takeLast(64).map { assertNotNull(assertNotNull(it.control).admission) }
        assertEquals((1L..64L).toList(), receipts.map { it.admissionSequence })
        assertEquals(live.read(1).entries, applied.admissions)
        assertEquals((2L..65L).toList(), applied.ledger.map { it.sequence })
        assertEquals(setOf(live.position), applied.ledger.map { it.logPosition }.toSet())
        assertEquals(65L, projection.recoveryLedger().issued)
        assertEquals(Balance(user, quote, Amount(10_800), Amount(19_200)), live.funds().currentBalance(user, quote))
        val repeated = apply(bytes)
        assertEquals(receipts, live.replies.takeLast(64).map { assertNotNull(assertNotNull(it.control).admission) })
        assertTrue(repeated.admissions.isEmpty() && repeated.ledger.isEmpty())
        assertEquals(65L, projection.recoveryLedger().issued)
        assertTrue(live.failures.isEmpty())
    }

    @Test
    fun `64건 접수의 둘째 응답 묶음에서도 재시도 비트와 최초 영수증이 유지된다`() {
        val retention =
            QueryRetentionConfiguration(
                "wide-admission-capacity",
                mapOf(market.marketId to QueryRetentionLimits(maxEntries = 40)),
            )
        val settings = configuration(inputContractVersion = 2, queryRetention = retention, compactGtcAdmission64Enabled = true)
        val funds = fixture(TradingServiceRole.FUNDS, settings = settings, results = true)
        prepare(funds, openingAmount = 10_000)
        val encoder = SplitOrderDeliveryCodec(2, sharedAdmissionRequests = true)
        val orders = (1L..64L).map { sequence -> admit(sequence, 1) }
        val bytes = assertNotNull(encoder.encodeSharedAdmissionBatch(100, orders, 1_344, true, true, allowCompactGtc64 = true))
        val before = funds.orderReplyFrames
        funds.replayBytes(bytes)
        assertEquals(2, funds.orderReplyFrames - before)
        val original = funds.replies.takeLast(64)
        assertEquals(List(40) { "ACCEPTED" } + List(24) { "RETRYABLE_CAPACITY" }, original.map { it.code })
        assertEquals(listOf(0, 32), original.indices.filter { original[it].settlementProgress != null })
        val secondHalf = assertNotNull(encoder.encodeSharedAdmissionBatch(200, orders.drop(32), 1_344, true, true))
        funds.replayBytes(secondHalf)
        val recovered = funds.replies.takeLast(32)
        assertEquals(original.drop(32).map { it.code to it.control?.admission }, recovered.map { it.code to it.control?.admission })
        assertEquals(Balance(user, quote, Amount(6_000), Amount(4_000)), funds.funds().currentBalance(user, quote))
    }

    @Test
    fun `지정가 IOC 접수 묶음의 예약 32건을 복구 원장에 기록하고 재생한다`() {
        val retention =
            QueryRetentionConfiguration(
                "ioc-admission-journal",
                mapOf(market.marketId to QueryRetentionLimits()),
                capabilityVersion = 2,
            )
        val settings = configuration(inputContractVersion = 2, queryRetention = retention, compactResultBatchEnabled = true)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(funds, openingAmount = 10_000)
        val snapshot = funds.snapshot()
        val snapshotPosition = funds.position
        val bytes = admissionBatch(timeInForce = TimeInForce.IOC)

        funds.replayBytes(bytes)

        val receipts = funds.replies.takeLast(32).map { assertNotNull(assertNotNull(it.control).admission) }
        assertEquals((1L..32L).toList(), receipts.map { it.admissionSequence })
        val reservations = (2L..33L).map { sequence -> assertNotNull(funds.funds().readLedgerBatch(sequence)) }
        assertEquals(setOf(funds.position), reservations.map { it.logPosition }.toSet())
        val balance = Balance(user, quote, Amount(6_800), Amount(3_200))
        assertEquals(balance, funds.funds().currentBalance(user, quote))

        val restored = fixture(TradingServiceRole.FUNDS, start = false, position = snapshotPosition, results = true, settings = settings)
        restored.service.onStart(restored.cluster, snapshotImage(snapshot))
        restored.replayBytes(bytes)
        assertEquals(funds.funds().ledgerProgress(), restored.funds().ledgerProgress())
        for (expected in reservations) {
            val saved = assertNotNull(restored.funds().readLedgerBatch(expected.sequence))
            assertEquals(expected.logPosition, saved.logPosition)
            assertEquals(
                expected.digestAfter(FundsLedgerBatch.GENESIS_DIGEST),
                saved.digestAfter(FundsLedgerBatch.GENESIS_DIGEST),
            )
        }

        restored.role(Cluster.Role.LEADER)
        val dispatch = restored.read(1).entries
        assertEquals(funds.read(1).entries, dispatch)
        assertEquals(List(32) { TimeInForce.IOC }, dispatch.map { it.order.timeInForce })
        restored.replayBytes(bytes)
        assertEquals(receipts, restored.replies.takeLast(32).map { assertNotNull(assertNotNull(it.control).admission) })
        assertEquals(funds.funds().ledgerProgress(), restored.funds().ledgerProgress())
        assertEquals(balance, restored.funds().currentBalance(user, quote))
        assertTrue(funds.failures.isEmpty() && restored.failures.isEmpty())
    }

    @Test
    fun `공개 호가는 유효한 빈 화면을 열고 원본 확인이 오래 멈추면 닫는다`() {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val bytes = SplitOrderDeliveryCodec(2).encode(1, SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256))
        val clock = AtomicLong()
        val nextRead = CompletableFuture<Long>()
        val resume = CountDownLatch(1)
        val source =
            SplitArchiveSource { afterPosition, consume ->
                if (afterPosition == 0L) {
                    consume(RecordedApplicationFrame(bytes, 64, 0, 1, timestamp))
                } else {
                    nextRead.complete(afterPosition)
                    resume.await()
                }
                SplitArchiveRead(64, true)
            }

        PublicOrderBookWorker(settings, newSource = { source }, nanoTime = clock::get).use { worker ->
            assertEquals(OrderQueryCode.QUERY_NOT_READY, worker.read().code)
            worker.start()
            assertEquals(64L, nextRead.get(5, TimeUnit.SECONDS))
            val empty = worker.read()
            assertEquals(OrderQueryCode.ORDER_BOOK_FOUND, empty.code)
            assertEquals(0L, empty.asOfMatchingResultSequence)
            assertEquals(emptyList(), empty.bids)
            assertEquals(emptyList(), empty.asks)

            clock.set(TimeUnit.SECONDS.toNanos(1))
            assertEquals(OrderQueryCode.QUERY_UNAVAILABLE, worker.read().code)
            assertNull(worker.read().bids)
            resume.countDown()
            awaitOrderBook(worker, OrderQueryCode.ORDER_BOOK_FOUND)
        }
    }

    @Test
    fun `공개 호가는 이미 공개한 Archive 경계를 검증한 뒤에만 복구를 완료한다`() {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(funds)
        assertEquals("ACCEPTED", funds.command(admit(1, 3)).code)
        assertEquals("ACCEPTED", funds.command(admit(2, 1)).code)
        val orders = funds.read(1).entries
        val archiveCodec = SplitOrderDeliveryCodec(2)
        val initBytes = archiveCodec.encode(1, SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256))
        val firstBytes = archiveCodec.encode(2, SplitOrderDeliveryCommand.Apply(orders[0]))
        val lastBytes = archiveCodec.encode(3, SplitOrderDeliveryCommand.Apply(orders[1]))
        val initialized = RecordedApplicationFrame(initBytes, 64, 0, 1, timestamp)
        val firstOrder = RecordedApplicationFrame(firstBytes, 128, 0, 1, timestamp)
        val lastOrder = RecordedApplicationFrame(lastBytes, 192, 0, 1, timestamp)
        val conflictingFunds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(conflictingFunds)
        assertEquals("ACCEPTED", conflictingFunds.command(admit(1, 4)).code)
        val conflictingOrder = conflictingFunds.read(1).entries.single()
        val conflictingBytes = archiveCodec.encode(2, SplitOrderDeliveryCommand.Apply(conflictingOrder))
        val conflictingFrame = RecordedApplicationFrame(conflictingBytes, 128, 0, 1, timestamp)
        val firstPagePublished = CompletableFuture<Unit>()
        val breakPage = CountDownLatch(1)
        val shortPageReplayed = CompletableFuture<Long>()
        val allowConflict = CountDownLatch(1)
        val conflictRejected = CompletableFuture<Long>()
        val allowRecovery = CountDownLatch(1)
        var opens = 0

        PublicOrderBookWorker(
            settings,
            newSource = {
                opens++
                if (opens == 1) {
                    SplitArchiveSource { afterPosition, consume ->
                        if (afterPosition == 0L) {
                            consume(initialized)
                            consume(firstOrder)
                            consume(lastOrder)
                            SplitArchiveRead(192, true)
                        } else {
                            firstPagePublished.complete(Unit)
                            breakPage.await()
                            consume(RecordedApplicationFrame(initBytes, 256, 0, 1, timestamp))
                            throw IllegalArgumentException("시험용 페이지 중간 실패")
                        }
                    }
                } else if (opens == 2) {
                    SplitArchiveSource { afterPosition, consume ->
                        when (afterPosition) {
                            0L -> {
                                consume(initialized)
                                SplitArchiveRead(64, true)
                            }

                            64L -> {
                                shortPageReplayed.complete(afterPosition)
                                allowConflict.await()
                                consume(conflictingFrame)
                                consume(lastOrder)
                                SplitArchiveRead(192, true)
                            }

                            else -> {
                                SplitArchiveRead(afterPosition, true)
                            }
                        }
                    }
                } else {
                    SplitArchiveSource { afterPosition, consume ->
                        if (afterPosition == 0L) {
                            conflictRejected.complete(afterPosition)
                            allowRecovery.await()
                            consume(initialized)
                            consume(firstOrder)
                            consume(lastOrder)
                        }
                        SplitArchiveRead(192, true)
                    }
                }
            },
        ).use { worker ->
            worker.start()
            firstPagePublished.get(5, TimeUnit.SECONDS)
            val original = worker.read()
            assertEquals(2L, original.asOfMatchingResultSequence)
            assertEquals("4", original.bids?.single()?.quantity)

            breakPage.countDown()
            assertEquals(64L, shortPageReplayed.get(5, TimeUnit.SECONDS))
            assertEquals(OrderQueryCode.QUERY_INCONSISTENT, worker.read().code)
            assertNull(worker.read().asOfMatchingResultSequence)
            allowConflict.countDown()

            assertEquals(0L, conflictRejected.get(5, TimeUnit.SECONDS))
            assertEquals(OrderQueryCode.QUERY_INCONSISTENT, worker.read().code)
            assertNull(worker.read().bids)
            allowRecovery.countDown()
            awaitOrderBook(worker, OrderQueryCode.ORDER_BOOK_FOUND)
            assertEquals(original, worker.read())
        }
    }

    @Test
    fun `확정 Archive의 연속성 위반을 공개 호가의 일시 연결 오류와 구분한다`() {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val source = SplitArchiveSource { _, _ -> throw SplitArchiveContinuityException("시험용 확정 로그 공백") }
        PublicOrderBookWorker(settings, newSource = { source }).use { worker ->
            worker.start()
            awaitOrderBook(worker, OrderQueryCode.QUERY_INCONSISTENT)
            assertNull(worker.read().bids)
        }
    }

    private fun awaitOrderBook(
        worker: PublicOrderBookWorker,
        code: OrderQueryCode,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (worker.read().code != code && System.nanoTime() - deadline < 0L) Thread.sleep(1)
        assertEquals(code, worker.read().code)
    }

    @Test
    fun `Archive 원본 모순을 차단하는 DB 쓰기가 실패하면 같은 이유로 재시도하고 원본을 더 읽지 않는다`() {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val marketId = market.marketId.value
        val positions = mapOf(marketId to 0L)
        val progress = OrderQueryFeedProgress("archive", 0, positions, positions, OrderQueryLifecycle.READY, 0, positions)
        val store = mock(OrderQueryFeedStore::class.java)
        `when`(store.progress()).thenReturn(progress)
        val reason = "확정 사실의 원문 불일치"
        val attempts = AtomicLong()
        val blocked = CountDownLatch(1)
        doAnswer {
            if (attempts.incrementAndGet() == 1L) throw IllegalStateException("차단 기록 중 DB 장애")
            blocked.countDown()
            null
        }.`when`(store).block(reason)

        val reads = AtomicLong()
        val funds =
            SplitArchiveSource { _, _ ->
                reads.incrementAndGet()
                throw IllegalArgumentException(reason)
            }
        val matching = SplitArchiveSource { _, _ -> error("자금 기록의 불일치 뒤 매칭 원본을 읽었습니다") }
        ArchiveOrderQueryFeedWorker(
            store,
            OrderQueryNamespace(settings.fundsLineage, setOf(marketId)),
            "archive",
            settings,
            funds,
            mapOf(settings.matchingLineage to matching),
        ).use { worker ->
            assertTrue(blocked.await(5, TimeUnit.SECONDS), "차단 기록 시도 횟수 ${attempts.get()}")
            assertTrue(worker.configurationVerificationFailed)
            assertNull(worker.verifiedConfigurationVersion)
        }
        assertEquals(2L, attempts.get())
        assertEquals(1L, reads.get())
    }

    @Test
    fun `DB 응답 대기 중 종료하면 추가 Archive를 읽지 않고 작업 스레드에서 원본을 닫는다`() {
        val settings = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val marketId = market.marketId.value
        val positions = mapOf(marketId to 0L)
        val progress = OrderQueryFeedProgress("archive", 0, positions, positions, OrderQueryLifecycle.INITIALIZING, 0, positions)
        val store = mock(OrderQueryFeedStore::class.java)
        val readingDb = CompletableFuture<Thread>()
        val shutdownRequested = CountDownLatch(1)
        val releaseDb = CountDownLatch(1)
        doAnswer {
            readingDb.complete(Thread.currentThread())
            try {
                releaseDb.await()
            } catch (_: InterruptedException) {
                shutdownRequested.countDown()
                releaseDb.await()
            }
            progress
        }.`when`(store).progress()

        val closedOn = ConcurrentLinkedQueue<Thread>()
        val reads = ConcurrentLinkedQueue<Long>()

        fun source(): SplitArchiveSource =
            object : SplitArchiveSource {
                override fun read(
                    afterPosition: Long,
                    consume: (RecordedApplicationFrame) -> Unit,
                ): SplitArchiveRead {
                    reads.add(afterPosition)
                    return SplitArchiveRead(0, false)
                }

                override fun close() {
                    closedOn.add(Thread.currentThread())
                }
            }
        val worker =
            ArchiveOrderQueryFeedWorker(
                store,
                OrderQueryNamespace(settings.fundsLineage, setOf(marketId)),
                "archive",
                settings,
                source(),
                mapOf(settings.matchingLineage to source()),
            )
        try {
            val workerThread = readingDb.get(5, TimeUnit.SECONDS)
            val close = CompletableFuture.runAsync(worker::close)
            try {
                assertTrue(shutdownRequested.await(5, TimeUnit.SECONDS))
                assertTrue(closedOn.isEmpty())
            } finally {
                releaseDb.countDown()
                close.get(5, TimeUnit.SECONDS)
            }
            assertTrue(reads.isEmpty())
            assertEquals(listOf(workerThread, workerThread), closedOn.toList())
        } finally {
            releaseDb.countDown()
            worker.close()
        }
    }

    @Test
    fun `초기화 전 snapshot과 다른 framework 위치 복원은 정상 완료하지 않는다`() {
        val uninitialized = fixture(TradingServiceRole.FUNDS)
        assertFailsWith<AgentTerminationException> { uninitialized.snapshot() }
        assertFalse(uninitialized.service.started)
        assertNotNull(uninitialized.service.failure)
        assertEquals(1, uninitialized.failures.size)
        val original = fixture(TradingServiceRole.FUNDS)
        original.initialize()
        val recording = original.snapshot()
        val wrongPosition = fixture(TradingServiceRole.FUNDS, start = false, position = original.position + 32)
        assertFailsWith<AgentTerminationException> { wrongPosition.service.onStart(wrongPosition.cluster, snapshotImage(recording)) }
        assertFalse(wrongPosition.service.started)
        assertNull(wrongPosition.service.activeGeneration())
    }

    @Test
    fun `결과 정산은 자금 로그에서 확정하고 매칭 로그에 ACK를 기록하기 전까지 결과를 남긴다`() {
        val funds = fixture(TradingServiceRole.FUNDS, results = true)
        prepare(funds)
        funds.command(admit(1, 1))
        val input = funds.read(1).entries.single()
        val matching = fixture(TradingServiceRole.MATCHING, results = true)
        matching.initialize()
        matching.command(SplitOrderDeliveryCommand.Apply(input))
        val result = matching.readResult(1).entries.single()
        val applied = funds.resultCommand(SplitResultDeliveryCommand.Apply(result))
        assertEquals("APPLIED", applied.code)
        assertEquals(1L, applied.ack?.through)
        assertEquals(configuration.resultTopologySha256, applied.topologySha256)
        assertEquals(Balance(user, quote, Amount(900), Amount(100)), funds.funds().currentBalance(user, quote))
        assertEquals(
            1L,
            funds
                .funds()
                .progress()
                .markets
                .single()
                .executedThrough,
        )
        assertEquals(
            0,
            funds
                .funds()
                .fundsRecoveryState()
                .dispatch.dispatchEntries,
            "결과가 명시 적용 ACK보다 먼저 도착해도 전달 근거가 된다",
        )
        assertEquals(1, matching.matching().recoveryState().resultEntries, "자금 정산 응답만으로 매칭 자료를 지우지 않는다")
        val recorded = matching.resultCommand(SplitResultDeliveryCommand.RecordAck(assertNotNull(applied.ack)))
        assertEquals("ACKNOWLEDGED", recorded.code)
        assertEquals(1L, recorded.resultIssued)
        assertEquals(1L, recorded.ack?.through)
        assertEquals(0, matching.matching().recoveryState().resultEntries)
        assertEquals(1, matching.matching().restingOrders(market.marketId).size)
        assertEquals(1, matching.matching().recoveryState().activeOrders)
        assertEquals(Balance(user, quote, Amount(900), Amount(100)), funds.funds().currentBalance(user, quote))
        assertEquals(
            "ACKNOWLEDGED",
            funds
                .command(
                    SplitOrderDeliveryCommand.RecordAck(assertNotNull(matching.command(SplitOrderDeliveryCommand.Apply(input)).ack)),
                ).code,
        )
        assertEquals(
            1L,
            funds
                .funds()
                .progress()
                .markets
                .single()
                .executedThrough,
        )
    }

    @Test
    fun `전체 체결 결과로 두 사용자 자산을 정산하고 같은 결과와 새 시각은 추가 정산하지 않는다`() {
        val funds = fixture(TradingServiceRole.FUNDS, results = true)
        prepare(funds)
        val seller = UserId("seller")
        val funding =
            DevelopmentBalanceCommandPayload(
                OpeningBalance("seller-opening", seller, market.baseAssetId, Amount(1)),
                "unused",
                Instant.EPOCH,
            )
        assertEquals("PREPARED", funds.command(control(BoundedTradingCommand.Funding(funding))).code)
        assertEquals("ISSUED", funds.command(control(BoundedTradingCommand.Rotate(seller, 0, 0))).code)
        assertEquals(
            "ACCEPTED",
            funds
                .command(
                    control(
                        BoundedTradingCommand.Admit(
                            RequestToken(seller, 0, 1, 1),
                            OrderIntent(market.marketId, 7, Side.SELL, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(1)),
                        ),
                    ),
                ).code,
        )
        val matching = fixture(TradingServiceRole.MATCHING, results = true)
        matching.initialize()
        matching.command(SplitOrderDeliveryCommand.Apply(funds.read(1).entries.single()))
        funds.resultCommand(SplitResultDeliveryCommand.Apply(matching.readResult(1).entries.single()))
        funds.command(admit(1, 1))
        matching.command(SplitOrderDeliveryCommand.Apply(funds.read(2).entries.single()))
        val result = matching.readResult(2).entries.single()
        assertEquals("APPLIED", funds.resultCommand(SplitResultDeliveryCommand.Apply(result)).code)
        val before = funds.funds().fundsRecoveryState()
        assertEquals(Balance(user, quote, Amount(900), Amount(0)), funds.funds().currentBalance(user, quote))
        assertEquals(Balance(user, market.baseAssetId, Amount(1), Amount(0)), funds.funds().currentBalance(user, market.baseAssetId))
        assertEquals(Balance(seller, quote, Amount(100), Amount(0)), funds.funds().currentBalance(seller, quote))
        assertEquals(Balance(seller, market.baseAssetId, Amount(0), Amount(0)), funds.funds().currentBalance(seller, market.baseAssetId))
        assertEquals("DUPLICATE", funds.resultCommand(SplitResultDeliveryCommand.Apply(result), timestamp + 1000).code)
        val after = funds.funds().fundsRecoveryState()
        assertEquals(before.financial.balances, after.financial.balances)
        assertEquals(before.financial.feeRevenueByAsset, after.financial.feeRevenueByAsset)
        assertEquals(before.results!!.receipts, after.results!!.receipts)
        assertTrue(after.financial.liveOrders.isEmpty())
        assertEquals(
            Instant.ofEpochMilli(timestamp),
            after.results!!
                .receipts
                .last()
                .appliedAt,
        )
        assertEquals(
            2L,
            after.results!!
                .streams
                .single()
                .resultThrough,
        )
    }

    @Test
    fun `결과 조회는 매칭 리더의 제한 큐를 통해 실행되고 역할 snapshot 종료마다 무효화된다`() {
        val matching = fixture(TradingServiceRole.MATCHING, results = true)
        matching.initialize()
        val stream = configuration.matchingConfiguration.resultStream(market.marketId)
        assertNull(matching.service.activeGeneration(), "매칭의 세대를 자금 source로 공개하지 않는다")
        val generation = assertNotNull(matching.service.activeResultGeneration())
        val waiting = (1..4).map { matching.service.readResults(generation, stream, 1, 1, 4096) }
        assertTrue(waiting.none { it.isDone })
        assertFailsWith<CompletionException> { matching.service.readResults(generation, stream, 1, 1, 4096).join() }
        matching.role(Cluster.Role.FOLLOWER)
        waiting.forEach { assertFailsWith<CompletionException> { it.join() } }
        assertNull(matching.service.activeResultGeneration())
        matching.role(Cluster.Role.LEADER)
        val next = assertNotNull(matching.service.activeResultGeneration())
        assertTrue(next > generation)
        assertFailsWith<CompletionException> { matching.service.readResults(generation, stream, 1, 1, 4096).join() }
        assertFailsWith<CompletionException> { matching.service.readResults(next, stream, 1, 9, 4096).join() }
        val current = matching.service.readResults(next, stream, 1, 1, 4096)
        matching.snapshot {
            assertNull(matching.service.activeResultGeneration())
            assertEquals(0, matching.service.doBackgroundWork(0))
            assertFailsWith<CompletionException> { current.join() }
        }
        assertTrue(assertNotNull(matching.service.activeResultGeneration()) > next)
        assertEquals(MatchingResultReadStatus.BATCH, matching.readResult(1).status)
        val pending = matching.service.readResults(assertNotNull(matching.service.activeResultGeneration()), stream, 1, 1, 4096)
        matching.service.onTerminate(matching.cluster)
        assertFailsWith<CompletionException> { pending.join() }
        assertNull(matching.service.activeResultGeneration())
    }

    @Test
    fun `자금 직접 조회는 적용된 순번만 공개하고 리더 전환과 복원 뒤에도 회수 경계를 유지한다`() {
        val settings = configuration(inputContractVersion = 2, directResultReads = true, maxFundsDispatchEntries = 2)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(funds)
        val generation = assertNotNull(funds.service.activeGeneration())
        val tail = assertNotNull(funds.service.readDispatch(generation, stream, 1, 2, 4_096).getNow(null))
        assertEquals(FundsDispatchReadStatus.BATCH, tail.status)
        assertTrue(tail.entries.isEmpty())
        assertEquals(1L, tail.nextSequence)
        val awaitingAdmission = funds.service.readDispatch(generation, stream, 2, 2, 4_096)
        assertFalse(awaitingAdmission.isDone)
        for (sequence in 1L..2L) assertEquals("ACCEPTED", funds.command(admit(sequence, 1)).code)
        val direct =
            CompletableFuture
                .supplyAsync { funds.service.readDispatch(generation, stream, 1, 2, 4_096).getNow(null) }
                .get(5, TimeUnit.SECONDS)
        val orders = assertNotNull(direct).entries
        assertEquals(listOf(1L, 2L), orders.map { it.dispatchSequence })
        val tooSmall = funds.service.readDispatch(generation, stream, 1, 1, 1).join()
        assertEquals(FundsDispatchReadStatus.BATCH_TOO_SMALL, tooSmall.status)
        assertFailsWith<CompletionException> { funds.service.readDispatch(generation, stream, 1, 65, 4_096).join() }
        val first = orders.first()
        val ack = SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(first.stream, 1, first.context))
        assertEquals("ACKNOWLEDGED", funds.command(ack).code)
        assertEquals("ACCEPTED", funds.command(admit(3, 1)).code)
        val afterWrap = funds.service.readDispatch(generation, stream, 2, 2, 4_096).join()
        assertEquals(listOf(2L, 3L), afterWrap.entries.map { it.dispatchSequence })
        val snapshot =
            funds.snapshot {
                assertNull(funds.service.activeGeneration())
                assertFailsWith<CompletionException> { awaitingAdmission.join() }
                assertFailsWith<CompletionException> { funds.service.readDispatch(generation, stream, 1, 2, 4_096).join() }
            }
        assertTrue(assertNotNull(funds.service.activeGeneration()) > generation)

        val restored = fixture(TradingServiceRole.FUNDS, start = false, position = funds.position, results = true, settings = settings)
        restored.service.onStart(restored.cluster, snapshotImage(snapshot))
        val second = orders.last()
        restored.replay(SplitOrderDeliveryCommand.RecordAck(FundsMatchingAppliedAck(second.stream, 2, second.context)))
        restored.replay(admit(4, 1))
        assertNull(restored.service.activeGeneration())
        restored.role(Cluster.Role.LEADER)
        val restoredGeneration = assertNotNull(restored.service.activeGeneration())
        val pruned = restored.service.readDispatch(restoredGeneration, stream, 1, 2, 4_096).join()
        assertEquals(FundsDispatchReadStatus.PRUNED, pruned.status)
        assertEquals(3L, pruned.nextSequence)
        assertEquals(2L, pruned.matchingAppliedThrough)
        assertEquals(4L, pruned.issued)
        val remaining = restored.service.readDispatch(restoredGeneration, stream, 3, 2, 4_096).join()
        assertEquals(listOf(3L, 4L), remaining.entries.map { it.dispatchSequence })
        restored.role(Cluster.Role.FOLLOWER)
        assertFailsWith<CompletionException> { restored.service.readDispatch(restoredGeneration, stream, 2, 2, 4_096).join() }
        assertTrue(restored.failures.isEmpty())
    }

    @Test
    fun `직접 조회는 리더의 확정 결과를 읽고 snapshot 이후에는 tail 재생까지 마친 순번을 공개한다`() {
        val settings = configuration(inputContractVersion = 2, directResultReads = true)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = settings)
        prepare(funds)
        for (sequence in 1L..3L) assertEquals("ACCEPTED", funds.command(admit(sequence, 1)).code)
        val fundsGeneration = assertNotNull(funds.service.activeGeneration())
        val dispatch = funds.service.readDispatch(fundsGeneration, stream, 1, 3, 4_096).join()
        val orders = dispatch.entries
        val matching = fixture(TradingServiceRole.MATCHING, results = true, settings = settings)
        matching.initialize()
        val service = matching.service
        val resultStream = settings.matchingConfiguration.resultStream(market.marketId)
        val generation = assertNotNull(service.activeResultGeneration())
        assertFalse(service.hasResultAt(generation, resultStream, 1))

        assertEquals("APPLIED", matching.command(SplitOrderDeliveryCommand.ApplyBatch(orders.take(2))).code)
        assertTrue(service.hasResultAt(generation, resultStream, 1))
        val read = service.readResults(generation, resultStream, 1, 2, 4_096)
        assertTrue(read.isDone, "서비스 배경 작업을 기다리지 않고 현재 세대에서 읽는다")
        val results = read.join().entries
        assertEquals(listOf(1L, 2L), results.map { it.resultSequence })
        val ack = assertNotNull(funds.resultCommand(SplitResultDeliveryCommand.ApplyBatch(results)).ack)
        val snapshot =
            matching.snapshot {
                assertFalse(service.hasResultAt(generation, resultStream, 1))
                assertFailsWith<CompletionException> { service.readResults(generation, resultStream, 1, 2, 4_096).join() }
            }
        assertTrue(assertNotNull(service.activeResultGeneration()) > generation)

        val restored =
            fixture(TradingServiceRole.MATCHING, start = false, position = matching.position, results = true, settings = settings)
        restored.service.onStart(restored.cluster, snapshotImage(snapshot))
        restored.replayResult(SplitResultDeliveryCommand.RecordAck(ack))
        restored.replay(SplitOrderDeliveryCommand.Apply(orders.last()))
        assertNull(restored.service.activeResultGeneration())
        restored.role(Cluster.Role.LEADER)
        val newGeneration = assertNotNull(restored.service.activeResultGeneration())
        assertFalse(restored.service.hasResultAt(newGeneration, resultStream, 1))
        assertTrue(restored.service.hasResultAt(newGeneration, resultStream, 3))
        val prunedRead = restored.service.readResults(newGeneration, resultStream, 1, 2, 4_096)
        assertTrue(prunedRead.isDone)
        val pruned = prunedRead.join()
        assertEquals(MatchingResultReadStatus.PRUNED, pruned.status)
        assertEquals(3L, pruned.nextSequence)
        val remaining = restored.service.readResults(newGeneration, resultStream, 3, 2, 4_096)
        assertTrue(remaining.isDone)
        assertEquals(
            3L,
            remaining
                .join()
                .entries
                .single()
                .resultSequence,
        )
    }

    @Test
    fun `결과 wire의 모드 역할 준비 상태와 GAP 및 잘못된 context를 구분한다`() {
        val legacy = fixture(TradingServiceRole.FUNDS)
        assertEquals("UNSUPPORTED_MODE", legacy.resultCommand(SplitResultDeliveryCommand.DescribePeer).code)
        val funds = fixture(TradingServiceRole.FUNDS, results = true)
        assertEquals("DESCRIBED", funds.resultCommand(SplitResultDeliveryCommand.DescribePeer).code)
        val stream = configuration.matchingConfiguration.resultStream(market.marketId)
        val context =
            configuration.topology.fundsManifest.markets
                .single()
        assertEquals("NOT_READY", funds.resultCommand(SplitResultDeliveryCommand.Progress(stream, context)).code)
        prepare(funds)
        funds.command(admit(1, 1))
        funds.command(admit(2, 1))
        val matching = fixture(TradingServiceRole.MATCHING, results = true)
        matching.initialize()
        funds.read(1).entries.forEach { matching.command(SplitOrderDeliveryCommand.Apply(it)) }
        assertEquals("WRONG_ROLE", matching.resultCommand(SplitResultDeliveryCommand.Apply(matching.readResult(1).entries.first())).code)
        val future = matching.readResult(2).entries.single()
        val gap = funds.resultCommand(SplitResultDeliveryCommand.Apply(future))
        assertEquals("GAP", gap.code)
        assertEquals(1L, gap.expectedSequence)
        assertNull(gap.ack)
        assertEquals(
            0L,
            funds
                .funds()
                .progress()
                .markets
                .single()
                .executedThrough,
        )
        assertEquals(Balance(user, quote, Amount(800), Amount(200)), funds.funds().currentBalance(user, quote))
        assertEquals(
            "INVALID_STREAM",
            funds.resultCommand(SplitResultDeliveryCommand.Progress(stream.copy(configurationVersion = 99), context)).code,
        )
        val first = matching.readResult(1).entries.first()
        assertEquals("APPLIED", funds.resultCommand(SplitResultDeliveryCommand.Apply(first)).code)
        val conflict =
            MatchingResultEnvelope(
                first.stream,
                first.resultSequence,
                first.input,
                first.outcome,
                first.reason,
                first.engineSequenceBefore + 1,
                first.engineSequenceAfter + 1,
                first.events.map { (it as OrderEnteredBook).copy(engineSequence = it.engineSequence + 1) },
                first.effects,
            )
        val rejected = funds.resultCommand(SplitResultDeliveryCommand.Apply(conflict))
        assertEquals("CONTENT_CONFLICT", rejected.code)
        assertNull(rejected.ack)
        assertEquals(
            1L,
            funds
                .funds()
                .progress()
                .markets
                .single()
                .executedThrough,
        )
        assertEquals("APPLIED", funds.resultCommand(SplitResultDeliveryCommand.Apply(future)).code)
    }

    @Test
    fun `기존 snapshot 및 신규 시장 전이 tail 재생은 주문장과 접수 원문을 보존한다`() {
        val previous = configuration(inputContractVersion = 2, archiveQueryEnabled = true)
        val nextMarket = MarketDefinition(MarketId("SECOND-QUOTE"), AssetId("SECOND"), quote, 0)
        val next = addMarket(previous, nextMarket)
        val activation = SplitOrderDeliveryCommand.ActivateMarkets(previous.topologySha256, next.topologySha256)
        val funds = fixture(TradingServiceRole.FUNDS, results = true, settings = previous)
        val matching = fixture(TradingServiceRole.MATCHING, results = true, settings = previous)
        prepare(funds)
        matching.initialize()
        val originalOrder = admit(1, 3)
        val originalReceipt = assertNotNull(funds.command(originalOrder).control?.admission)
        val dispatch = funds.read(1).entries.single()
        assertEquals("APPLIED", matching.command(SplitOrderDeliveryCommand.Apply(dispatch)).code)
        val result = matching.readResult(1).entries.single()
        assertEquals("APPLIED", funds.resultCommand(SplitResultDeliveryCommand.Apply(result)).code)
        val originalMarketStream = previous.dispatchConfiguration.stream(market.marketId)

        val restoredMatching = fixture(TradingServiceRole.MATCHING, false, matching.position, results = true, settings = next)
        restoredMatching.service.onStart(restoredMatching.cluster, snapshotImage(matching.snapshot()))
        assertEquals(7L, restoredMatching.service.activeConfigurationVersion)
        assertFalse(restoredMatching.service.targetConfigurationReady)
        restoredMatching.replay(activation)
        restoredMatching.role(Cluster.Role.LEADER)
        assertTrue(restoredMatching.service.targetConfigurationReady)
        assertEquals(
            dispatch.order.orderId,
            restoredMatching
                .matching()
                .restingOrders(market.marketId)
                .single()
                .orderId,
        )
        assertTrue(restoredMatching.matching().restingOrders(nextMarket.marketId).isEmpty())
        assertEquals(result, restoredMatching.readResult(1).entries.single())

        val restoredFunds = fixture(TradingServiceRole.FUNDS, false, funds.position, results = true, settings = next)
        restoredFunds.service.onStart(restoredFunds.cluster, snapshotImage(funds.snapshot()))
        assertFalse(restoredFunds.service.targetConfigurationReady)
        restoredFunds.replay(activation)
        restoredFunds.role(Cluster.Role.LEADER)
        assertEquals(8L, restoredFunds.service.activeConfigurationVersion)
        assertEquals(originalMarketStream, next.dispatchConfiguration.stream(market.marketId))
        assertEquals(8L, next.dispatchConfiguration.stream(nextMarket.marketId).configurationVersion)
        assertEquals(originalReceipt, restoredFunds.command(originalOrder).control?.admission)
        assertEquals("EXECUTION_CONTEXT_MISMATCH", restoredFunds.command(admit(2, 1)).code)
        assertEquals("ALREADY_ACTIVATED", restoredFunds.command(activation).code)
        val reserved = Balance(user, quote, Amount(700), Amount(300))
        assertEquals(reserved, restoredFunds.funds().currentBalance(user, quote))

        val newSnapshot = restoredFunds.snapshot()
        val reopened = fixture(TradingServiceRole.FUNDS, false, restoredFunds.position, results = true, settings = next)
        reopened.service.onStart(reopened.cluster, snapshotImage(newSnapshot))
        reopened.role(Cluster.Role.LEADER)
        assertEquals(8L, reopened.service.activeConfigurationVersion)
        assertEquals(originalReceipt, reopened.command(originalOrder).control?.admission)
        assertEquals(reserved, reopened.funds().currentBalance(user, quote))
    }

    @Test
    fun `매칭이 먼저 활성화되면 이전 자금 배치 확인은 재연결하고 두 배치가 같아진 뒤 정산 전송을 연다`() {
        checkFundsBridge(false)
    }

    @Test
    fun `실시간 마켓 추가는 자금이 전환할 때까지 기존 정산만 계속하고 확인한 버전에서 후퇴하지 않는다`() {
        checkFundsBridge(true)
    }

    private fun checkFundsBridge(live: Boolean) {
        val key =
            if (live) {
                val pair =
                    java.security.KeyPairGenerator
                        .getInstance("Ed25519")
                        .generateKeyPair()
                java.util.Base64
                    .getEncoder()
                    .encodeToString(pair.public.encoded)
            } else {
                null
            }
        val previous = configuration(inputContractVersion = 2, archiveQueryEnabled = true, policyPublicKey = key)
        val market = MarketDefinition(MarketId("SECOND-QUOTE"), AssetId("SECOND"), quote, 0)
        val next = addMarket(previous, market)
        val fundsEndpoint = SplitOrderDeliveryEndpoint("/unused-driver", "0=localhost:9000", "localhost:0", 198, 2)
        val matchingEndpoint = fundsEndpoint.copy(clusterId = 199)
        var fundsTopology = previous.resultTopologySha256
        var now = 0L
        var retries = 0
        val wire = SplitResultDeliveryCodec(2)
        val factory =
            SplitResultDeliveryConnectionFactory { endpoint, _, receive ->
                var pending: Long? = null
                val funds = endpoint == fundsEndpoint
                val connection =
                    object : SplitResultDeliveryConnection {
                        override val isClosed = false

                        override fun offer(bytes: ByteArray): Long {
                            val request = wire.decode(bytes)
                            assertEquals(SplitResultDeliveryCommand.DescribePeer, request.command)
                            pending = request.correlationId
                            return 1
                        }

                        override fun poll(): Int {
                            val correlation = pending ?: return 0
                            pending = null
                            receive(
                                SplitResultDeliveryReply(
                                    correlation,
                                    "DESCRIBED",
                                    if (funds) TradingServiceRole.FUNDS else TradingServiceRole.MATCHING,
                                    if (funds) next.fundsLineage else next.matchingLineage,
                                    if (funds) fundsTopology else next.resultTopologySha256,
                                    1,
                                    lifecycle = TradingLifecycle.RUNNING,
                                ),
                            )
                            return 1
                        }

                        override fun keepAlive() = true

                        override fun close() = Unit
                    }
                object : SplitResultDeliveryConnectAttempt {
                    override fun poll(): SplitResultDeliveryConnection = connection

                    override fun close() = Unit
                }
            }
        lateinit var transport: MatchingResultDeliveryTransport
        transport =
            MatchingResultDeliveryTransport(
                next,
                fundsEndpoint,
                matchingEndpoint,
                next.resultDeliveryLimits,
                factory,
                isCurrentGeneration = { true },
                onFundsReply = { error("업무 응답을 받을 단계가 아닙니다") },
                onMatchingReply = { error("업무 응답을 받을 단계가 아닙니다") },
                onReconnectRequired = { _, _, role ->
                    assertEquals(TradingServiceRole.FUNDS, role)
                    retries++
                    transport.close(role)
                    transport.retryAfter(now + 1, role)
                },
                nanoTime = { now },
            )
        transport.use {
            repeat(2) { transport.poll(now) }
            assertEquals(if (live) 0 else 1, retries)
            assertEquals(live, transport.ready)
            assertTrue(transport.matchingReady)
            val current = next.matchingConfiguration.resultStream(this.market.marketId)
            val appended = next.matchingConfiguration.resultStream(market.marketId)
            if (live) {
                assertTrue(transport.acceptsResultStream(current))
                assertFalse(transport.acceptsResultStream(appended))
            }

            fundsTopology = next.resultTopologySha256
            now += next.resultDeliveryLimits.keepAliveNs
            repeat(2) { transport.poll(now) }
            assertTrue(transport.ready)
            assertTrue(transport.acceptsResultStream(appended))
            assertEquals(if (live) 0 else 1, retries)
            if (live) {
                fundsTopology = previous.resultTopologySha256
                transport.close(TradingServiceRole.FUNDS)
                assertFailsWith<IllegalArgumentException> { repeat(2) { transport.poll(now) } }
            }
        }
    }

    private fun addMarket(
        previous: SplitTradingConfiguration,
        market: MarketDefinition,
    ): SplitTradingConfiguration {
        val before = previous.topology.fundsManifest
        val existing = before.markets.single()
        val registered =
            MarketRegistry(
                listOf(
                    ConfiguredMarket(existing.market, existing.feePolicySnapshot, quoteAssetScale = 0),
                    ConfiguredMarket(market, existing.feePolicySnapshot, quoteAssetScale = 0),
                ),
                configurationVersion = 8,
                contentSha256 = "a".repeat(64),
            )
        assertFailsWith<IllegalArgumentException> { marketActivationManifest(before, registered) }
        assertFailsWith<IllegalArgumentException> { marketActivationManifest(before, registered, legacyAssetScales = mapOf(quote to 6)) }
        val manifest = marketActivationManifest(before, registered, legacyAssetScales = mapOf(quote to 0))
        val contexts = manifest.markets
        val assignments = previous.topology.assignments + TradingMarketAssignment(market.marketId, previous.matchingLineage, 1)
        val topology = TradingRoleTopology(manifest, assignments)

        fun declaration(
            role: TradingServiceRole,
            lineage: ClusterLineage,
        ) = TradingRoleDeclaration(role, lineage, 8, contexts, assignments.associate { it.marketId to it.ownershipEpoch })

        val dispatch = previous.dispatchLimits
        val matching = previous.matchingLimits
        return SplitTradingConfiguration(
            topology,
            declaration(TradingServiceRole.FUNDS, previous.fundsLineage),
            declaration(TradingServiceRole.MATCHING, previous.matchingLineage),
            dispatchLimits =
                FundsDispatchLimits(
                    dispatch.marketLimits + (market.marketId to dispatch.marketLimits.values.single()),
                    dispatch.maxDispatchEntries,
                    dispatch.maxDispatchBytes,
                    dispatch.maxActiveOrders,
                    dispatch.maxActiveBytes,
                ),
            matchingLimits =
                MatchingIntakeLimits(
                    matching.marketLimits + (market.marketId to matching.marketLimits.values.single()),
                    matching.maxResultEntries,
                    matching.maxResultBytes,
                    matching.maxActiveOrders,
                    matching.maxActiveBytes,
                    matching.maxSingleResultBytes,
                    matching.maxResultEvents,
                    matching.maxCandidateEvents,
                ),
            resultLimits = previous.resultLimits,
            deliveryLimits = previous.deliveryLimits,
            resultDeliveryLimits = previous.resultDeliveryLimits,
            inputContractVersion = 2,
            archiveQueryEnabled = true,
            previousConfiguration = previous,
            policyPublicKey = previous.policyPublicKey,
        )
    }

    @Test
    fun `자금 snapshot 뒤 결과 tail은 최초 시각으로 정산하고 매칭 ACK tail은 payload 회수를 복원한다`() {
        val funds = fixture(TradingServiceRole.FUNDS, results = true)
        prepare(funds)
        funds.command(admit(1, 1))
        val matching = fixture(TradingServiceRole.MATCHING, results = true)
        matching.initialize()
        matching.command(SplitOrderDeliveryCommand.Apply(funds.read(1).entries.single()))
        val result = matching.readResult(1).entries.single()
        val fundsSnapshot = funds.snapshot()
        val fundsPosition = funds.position
        val matchingSnapshot = matching.snapshot()
        val matchingPosition = matching.position
        val restoredFunds = fixture(TradingServiceRole.FUNDS, start = false, position = fundsPosition, results = true)
        restoredFunds.service.onStart(restoredFunds.cluster, snapshotImage(fundsSnapshot))
        restoredFunds.replayResult(SplitResultDeliveryCommand.Apply(result))
        assertTrue(restoredFunds.resultReplies.isEmpty(), "팔로워 tail replay는 원격 응답을 송신하지 않는다")
        assertEquals(
            Instant.ofEpochMilli(timestamp),
            restoredFunds
                .funds()
                .fundsRecoveryState()
                .results!!
                .receipts
                .single()
                .appliedAt,
        )
        restoredFunds.role(Cluster.Role.LEADER)
        val duplicate = restoredFunds.resultCommand(SplitResultDeliveryCommand.Apply(result), timestamp + 999)
        assertEquals("DUPLICATE", duplicate.code)
        val restoredMatching = fixture(TradingServiceRole.MATCHING, start = false, position = matchingPosition, results = true)
        restoredMatching.service.onStart(restoredMatching.cluster, snapshotImage(matchingSnapshot))
        assertNull(restoredMatching.service.activeResultGeneration(), "onStart만으로 tail 이후 리더 송신을 열지 않는다")
        assertEquals(1, restoredMatching.matching().recoveryState().resultEntries)
        restoredMatching.replayResult(SplitResultDeliveryCommand.RecordAck(assertNotNull(duplicate.ack)))
        assertTrue(restoredMatching.resultReplies.isEmpty())
        assertEquals(0, restoredMatching.matching().recoveryState().resultEntries)
        restoredMatching.role(Cluster.Role.LEADER)
        assertEquals(MatchingResultReadStatus.PRUNED, restoredMatching.readResult(1).status)
        assertEquals(1, restoredMatching.matching().restingOrders(market.marketId).size)
        val afterAck = restoredMatching.snapshot()
        val finalMatching = fixture(TradingServiceRole.MATCHING, start = false, position = restoredMatching.position, results = true)
        finalMatching.service.onStart(finalMatching.cluster, snapshotImage(afterAck))
        assertEquals(0, finalMatching.matching().recoveryState().resultEntries)
        assertEquals(
            1L,
            finalMatching
                .matching()
                .recoveryState()
                .streams
                .single()
                .fundsSettledThrough,
        )
    }

    @Test
    fun `사건 순번 산술 overflow는 소유자를 종료하지 않고 malformed로 거절한다`() {
        val funds = fixture(TradingServiceRole.FUNDS, results = true)
        prepare(funds)
        funds.command(admit(1, 1))
        val matching = fixture(TradingServiceRole.MATCHING, results = true)
        matching.initialize()
        matching.command(SplitOrderDeliveryCommand.Apply(funds.read(1).entries.single()))
        val result = matching.readResult(1).entries.single()
        val original = resultCodec.encode(101, SplitResultDeliveryCommand.Apply(result))
        val wire = SplitResultCommand.parseFrom(original.copyOfRange(SplitResultDeliveryCodec.HEADER_BYTES, original.size))
        val body =
            wire
                .toBuilder()
                .setApply(
                    wire.apply
                        .toBuilder()
                        .setEngineSequenceBefore(Long.MAX_VALUE)
                        .setEngineSequenceAfter(Long.MAX_VALUE),
                ).build()
                .toByteArray()
        val malformed = ByteArray(SplitResultDeliveryCodec.HEADER_BYTES + body.size)
        original.copyInto(malformed, endIndex = SplitResultDeliveryCodec.HEADER_BYTES)
        ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putInt(8, body.size)
        body.copyInto(malformed, SplitResultDeliveryCodec.HEADER_BYTES)
        funds.service.onSessionMessage(funds.session, timestamp, UnsafeBuffer(malformed), 0, malformed.size, Header(0, 0))
        assertEquals(1L, funds.service.malformedMessages)
        assertTrue(funds.service.started)
        assertTrue(funds.service.tradingReady)
        assertNull(funds.service.failure)
        assertTrue(funds.resultReplies.isEmpty())
        assertEquals(
            0L,
            funds
                .funds()
                .progress()
                .markets
                .single()
                .executedThrough,
        )
        assertEquals(Balance(user, quote, Amount(900), Amount(100)), funds.funds().currentBalance(user, quote))
        assertEquals(1, matching.matching().recoveryState().resultEntries)
        assertEquals("APPLIED", funds.resultCommand(SplitResultDeliveryCommand.Apply(result)).code)
        assertEquals(
            1L,
            funds
                .funds()
                .progress()
                .markets
                .single()
                .executedThrough,
        )
    }

    private fun prepare(
        fixture: Fixture,
        openingAmount: Long = 1_000,
    ) {
        fixture.initialize()
        val opening = OpeningBalance("opening", user, quote, Amount(openingAmount))
        val funding = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        assertEquals("PREPARED", fixture.command(control(BoundedTradingCommand.Funding(funding))).code)
        assertEquals("ISSUED", fixture.command(control(BoundedTradingCommand.Rotate(user, 0, 0))).code)
    }

    private fun admit(
        sequence: Long,
        quantity: Long,
        timeInForce: TimeInForce = TimeInForce.GTC,
    ) = control(
        BoundedTradingCommand.Admit(
            RequestToken(user, 0, 1, sequence),
            OrderIntent(market.marketId, 7, Side.BUY, OrderType.LIMIT, timeInForce, Price(100), Quantity(quantity)),
            allowLimitIoc = timeInForce == TimeInForce.IOC,
            allowLimitFok = timeInForce == TimeInForce.FOK,
        ),
    )

    private fun control(command: BoundedTradingCommand) = SplitOrderDeliveryCommand.Control(command)

    private fun admissionBatch(
        batchAcceptedReplies: Boolean = false,
        includeSettlementProgress: Boolean = false,
        timeInForce: TimeInForce = TimeInForce.GTC,
    ): ByteArray {
        val encoder = SplitOrderDeliveryCodec(inputContractVersion = 2, sharedAdmissionRequests = true)
        val commands = (1L..32L).map { sequence -> admit(sequence, 1, timeInForce) }
        return assertNotNull(
            encoder.encodeSharedAdmissionBatch(
                100,
                commands,
                SplitOrderDeliveryCodec.MAX_SHARED_ADMISSION_BYTES,
                batchAcceptedReplies,
                includeSettlementProgress,
            ),
        )
    }

    private fun fixture(
        role: TradingServiceRole,
        start: Boolean = true,
        position: Long = 0,
        results: Boolean = false,
        settings: SplitTradingConfiguration = configuration,
    ): Fixture {
        val fixture = Fixture(role, position, results, settings)
        if (start) {
            fixture.service.onStart(fixture.cluster, null)
            fixture.role(Cluster.Role.LEADER)
        }
        return fixture
    }

    private inner class Fixture(
        role: TradingServiceRole,
        var position: Long,
        results: Boolean,
        private val settings: SplitTradingConfiguration,
    ) {
        private val codec = SplitOrderDeliveryCodec(settings.inputContractVersion)
        private val resultCodec = SplitResultDeliveryCodec(settings.inputContractVersion)
        val cluster = mock(Cluster::class.java)
        val session = mock(ClientSession::class.java)
        val replies = mutableListOf<SplitOrderDeliveryReply>()
        val resultReplies = mutableListOf<SplitResultDeliveryReply>()
        val failures = mutableListOf<Throwable>()
        var blockBatchedOffers = false
        var orderReplyFrames = 0
            private set
        val service = SplitTradingClusterAdapter(role, settings, failures::add, results)
        private var correlation = 0L

        init {
            `when`(cluster.timeUnit()).thenReturn(TimeUnit.MILLISECONDS)
            `when`(cluster.role()).thenReturn(Cluster.Role.FOLLOWER)
            `when`(cluster.logPosition()).thenAnswer { position }
            `when`(cluster.idleStrategy()).thenReturn(mock(IdleStrategy::class.java))
            doAnswer { invocation ->
                val buffer = invocation.getArgument<DirectBuffer>(0)
                val bytes = ByteArray(invocation.getArgument<Int>(2))
                buffer.getBytes(invocation.getArgument(1), bytes)
                if ((bytes[0].toInt() and 255) == 89 && bytes[1] == 0.toByte()) {
                    resultReplies.add(resultCodec.decodeReply(bytes))
                } else {
                    val decoded = codec.decodeReplies(bytes)
                    if (blockBatchedOffers && decoded.size > 1) return@doAnswer -2L
                    orderReplyFrames++
                    replies.addAll(decoded)
                }
                1L
            }.`when`(session).offer(any(DirectBuffer::class.java), anyInt(), anyInt())
        }

        fun role(role: Cluster.Role) {
            `when`(cluster.role()).thenReturn(role)
            service.onRoleChange(role)
        }

        fun initialize() {
            assertEquals("INITIALIZED", command(SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256)).code)
        }

        fun command(command: SplitOrderDeliveryCommand): SplitOrderDeliveryReply {
            replay(command)
            return replies.last()
        }

        fun replay(command: SplitOrderDeliveryCommand) {
            val bytes = codec.encode(++correlation, command)
            replayBytes(bytes)
        }

        fun replayBytes(bytes: ByteArray) {
            position += 64
            // 실제 ingress callback처럼 offset 앞의 바이트를 건드리지 않고 본문 구간만 해석한다.
            val frame = ByteArray(bytes.size + 32)
            bytes.copyInto(frame, 32)
            service.onSessionMessage(session, timestamp, UnsafeBuffer(frame), 32, bytes.size, Header(0, 0))
        }

        fun resultCommand(
            command: SplitResultDeliveryCommand,
            at: Long = timestamp,
        ): SplitResultDeliveryReply {
            replayResult(command, at)
            return resultReplies.last()
        }

        fun replayResult(
            command: SplitResultDeliveryCommand,
            at: Long = timestamp,
        ) {
            val bytes = resultCodec.encode(++correlation, command)
            position += 64
            val frame = ByteArray(bytes.size + 32)
            bytes.copyInto(frame, 32)
            service.onSessionMessage(session, at, UnsafeBuffer(frame), 32, bytes.size, Header(0, 0))
        }

        fun readResult(from: Long) =
            service
                .readResults(
                    assertNotNull(service.activeResultGeneration()),
                    settings.matchingConfiguration.resultStream(market.marketId),
                    from,
                    8,
                    2L * 1024 * 1024,
                ).also {
                    assertFalse(it.isDone)
                    service.doBackgroundWork(0)
                }.join()

        fun read(from: Long) =
            service
                .readDispatch(assertNotNull(service.activeGeneration()), stream, from, 64, 256L * 1024)
                .also {
                    assertFalse(it.isDone)
                    service.doBackgroundWork(0)
                }.join()

        fun funds(): BoundedFundingState = checkNotNull(SplitServiceInspection.funds(service))

        fun matching(): ReservedMatchingState = checkNotNull(SplitServiceInspection.matching(service))

        fun snapshot(duringWrite: () -> Unit = {}): List<ByteArray> {
            val chunks = mutableListOf<ByteArray>()
            val publication = mock(ExclusivePublication::class.java)
            doAnswer { invocation ->
                duringWrite()
                val bytes = ByteArray(invocation.getArgument<Int>(2))
                invocation.getArgument<DirectBuffer>(0).getBytes(invocation.getArgument(1), bytes)
                chunks.add(bytes)
                1L
            }.`when`(publication).offer(any(DirectBuffer::class.java), anyInt(), anyInt())
            service.onTakeSnapshot(publication)
            return chunks
        }
    }

    private fun snapshotImage(chunks: List<ByteArray>): Image {
        val image = mock(Image::class.java)
        var index = 0
        `when`(image.isEndOfStream).thenAnswer { index == chunks.size }
        val header = mock(Header::class.java)
        `when`(header.flags()).thenReturn(FrameDescriptor.UNFRAGMENTED.toByte())
        doAnswer { invocation ->
            if (index == chunks.size) {
                0
            } else {
                val bytes = chunks[index++]
                invocation.getArgument<FragmentHandler>(0).onFragment(UnsafeBuffer(bytes), 0, bytes.size, header)
                1
            }
        }.`when`(image).poll(any(FragmentHandler::class.java), anyInt())
        return image
    }

    private fun configuration(
        inputContractVersion: Int = 1,
        maxMatchingResults: Int = 8_192,
        queryRetention: QueryRetentionConfiguration? = null,
        archiveQueryEnabled: Boolean = false,
        directResultReads: Boolean = false,
        compactResultBatchEnabled: Boolean = false,
        maxFundsDispatchEntries: Int = 2_048,
        compactGtcAdmission64Enabled: Boolean = false,
        feeRates: MakerTakerFeeRates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO),
        policyPublicKey: String? = null,
    ): SplitTradingConfiguration {
        val context =
            TradingMarketContext(
                market,
                TradingFeePolicySnapshot(
                    FeeProductType.SPOT,
                    FeeTier.NORMAL,
                    1,
                    feeRates,
                ),
                0,
            )
        val manifest =
            TradingClusterManifest(
                ClusterLineage(10, 11),
                "split-service-test",
                "0".repeat(64),
                "1".repeat(64),
                7,
                listOf(context),
                TradingResourceLimits(),
            )
        val matchingLineage = ClusterLineage(20, 21)
        val topology = TradingRoleTopology(manifest, listOf(TradingMarketAssignment(market.marketId, matchingLineage, 1)))

        fun declaration(
            role: TradingServiceRole,
            lineage: ClusterLineage,
        ) = TradingRoleDeclaration(
            role,
            lineage,
            7,
            listOf(context),
            mapOf(market.marketId to 1),
        )
        return SplitTradingConfiguration(
            topology,
            declaration(TradingServiceRole.FUNDS, manifest.lineage),
            declaration(TradingServiceRole.MATCHING, matchingLineage),
            inputContractVersion = inputContractVersion,
            archiveQueryEnabled = archiveQueryEnabled,
            policyPublicKey = policyPublicKey,
            dispatchLimits =
                if (inputContractVersion == 2) {
                    FundsDispatchLimits(
                        mapOf(
                            market.marketId to
                                MarketFundsDispatchLimits(
                                    maxDispatchEntries = maxFundsDispatchEntries,
                                    maxDispatchBytes = 1_048_576,
                                    maxActiveBytes = 1_048_576,
                                ),
                        ),
                        maxDispatchBytes = 1_048_576,
                        maxActiveBytes = 1_048_576,
                    )
                } else {
                    FundsDispatchLimits.defaults(manifest)
                },
            matchingLimits =
                MatchingIntakeLimits(
                    mapOf(market.marketId to MarketMatchingIntakeLimits(maxResultEntries = maxMatchingResults)),
                    maxResultEntries = maxMatchingResults,
                ),
            queryRetention = queryRetention,
            directResultReads = directResultReads,
            transferBatchEnabled = compactResultBatchEnabled,
            compactResultBatchEnabled = compactResultBatchEnabled,
            compactGtcAdmission64Enabled = compactGtcAdmission64Enabled,
        )
    }
}
