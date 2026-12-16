package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationFrame
import com.exchange.core.api.ledger.stream.application.model.LedgerPublicationPosition
import com.exchange.core.api.ledger.stream.application.model.PreencodedLedgerPublicationFrame
import com.exchange.core.api.ledger.stream.application.port.FundsLedgerPublisher
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.ArchiveFundsLedgerPublication
import com.exchange.core.api.trading.infrastructure.aeron.feed.ledger.PreencodedArchiveLedger
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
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
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ArchiveFundsLedgerPublicationTest {
    private val buyer = UserId("buyer")
    private val quote = AssetId("USDT")
    private val market = MarketDefinition(MarketId("BTC-USDT"), AssetId("BTC"), quote, 0)
    private val lineage = ClusterLineage(41, 42)
    private val configuration = configuration()
    private val frames = recordedCommands()
    private val opening = LedgerPublicationPosition(128, 1)
    private val reserved = LedgerPublicationPosition(256, 33)

    @Test
    fun `입금과 32건의 예약을 각 원본 프레임의 분개와 마지막 순번으로 발행한다`() {
        val publisher = RecordingPublisher()
        ArchiveFundsLedgerPublication(archive(), configuration, publisher).use { publication ->
            assertNull(publication.start())
            assertTrue(publication.publishNext())
            assertFalse(publication.publishNext())
        }

        assertEquals(listOf(listOf(opening, reserved)), publisher.pages)
        assertEquals(listOf(opening, reserved), publisher.sent.map { it.position })
        val (funding, reservations) = publisher.sent
        val first = funding.batches.single()
        assertEquals(lineage, first.lineage)
        assertEquals(1L, first.sequence)
        assertEquals(128L, first.logPosition)
        val transaction = first.transactions.single()
        assertEquals(LedgerTransactionType.OPENING, transaction.transactionType)
        assertEquals(
            listOf(
                LedgerPosting("SYSTEM:USDT:DEVELOPMENT_FUNDING", quote, LedgerPostingSide.DEBIT, Amount(10_000)),
                LedgerPosting("USER:buyer:USDT:AVAILABLE", quote, LedgerPostingSide.CREDIT, Amount(10_000)),
            ),
            transaction.postings,
        )
        assertEquals((2L..33L).toList(), reservations.batches.map { it.sequence })
        for (batch in reservations.batches) {
            assertEquals(lineage, batch.lineage)
            assertEquals(256L, batch.logPosition)
            val reserve = batch.transactions.single()
            assertEquals(LedgerTransactionType.RESERVE, reserve.transactionType)
            assertEquals(
                listOf(
                    LedgerPosting("USER:buyer:USDT:AVAILABLE", quote, LedgerPostingSide.DEBIT, Amount(100)),
                    LedgerPosting("USER:buyer:USDT:HOLD", quote, LedgerPostingSide.CREDIT, Amount(100)),
                ),
                reserve.postings,
            )
        }
    }

    @Test
    fun `트랜잭션 순번 한도가 달라도 원본 프레임을 나누지 않는다`() {
        val expected = mapOf(32 to listOf(listOf(opening), listOf(reserved)), 33 to listOf(listOf(opening, reserved)))
        for ((limit, pages) in expected) {
            val publisher = RecordingPublisher()
            ArchiveFundsLedgerPublication(archive(), configuration, publisher, maxTransactionSequences = limit).use { publication ->
                assertNull(publication.start())
                assertEquals(reserved, publication.publishThrough(reserved.logPosition))
            }
            assertEquals(pages, publisher.pages)
            assertEquals((1L..33L).toList(), publisher.sent.flatMap { frame -> frame.batches.map { it.sequence } })
        }
    }

    @Test
    fun `예약 발행에 실패하면 같은 작업을 재사용할 수 없고 새 작업은 입금을 건너뛰고 예약부터 발행한다`() {
        val interrupted = RecordingPublisher(failAt = reserved)
        ArchiveFundsLedgerPublication(archive(), configuration, interrupted).use { publication ->
            publication.start()
            assertEquals(opening, publication.publishThrough(opening.logPosition))
            assertFailsWith<PublicationFailed> { publication.publishThrough(reserved.logPosition) }
            assertFailsWith<IllegalStateException> { publication.publishNext() }
        }
        assertEquals(listOf(opening), interrupted.sent.map { it.position })

        val restart = RecordingPublisher(saved = interrupted.resumePosition())
        Executors.newSingleThreadExecutor().use { replayExecutor ->
            ArchiveFundsLedgerPublication(archive(), configuration, restart, replayExecutor).use { publication ->
                assertEquals(opening, publication.start())
                assertTrue(restart.sent.isEmpty())
                assertEquals(reserved, publication.publishThrough(reserved.logPosition))
            }
        }
        assertEquals(listOf(reserved), restart.sent.map { it.position })
        val reservations = restart.sent.single().batches
        assertEquals((2L..33L).toList(), reservations.map { it.sequence })
    }

    @Test
    fun `발행 대기 중 다음 범위를 읽되 발행 실패 시 읽어 둔 분개를 건너뛰지 않는다`() {
        val owner = Thread.currentThread()
        val firstPublishEntered = CountDownLatch(1)
        val nextReadCompleted = CompletableFuture<Pair<Long, Thread>>()
        val underlyingArchive = archive()
        val source =
            object : SplitArchiveSource by underlyingArchive {
                override fun read(
                    afterPosition: Long,
                    consume: (RecordedApplicationFrame) -> Unit,
                ): SplitArchiveRead {
                    if (afterPosition == 0L) {
                        val read = underlyingArchive.readThrough(afterPosition, opening.logPosition, consume)
                        return read.copy(caughtUp = false, livePosition = reserved.logPosition)
                    }
                    assertTrue(firstPublishEntered.await(5, TimeUnit.SECONDS))
                    val read = underlyingArchive.readThrough(afterPosition, reserved.logPosition, consume)
                    nextReadCompleted.complete(afterPosition to Thread.currentThread())
                    return read
                }
            }
        val committed = RecordingPublisher()
        val publishAttempts = ConcurrentLinkedQueue<Pair<Thread, List<LedgerPublicationPosition>>>()
        val publisher =
            object : FundsLedgerPublisher by committed {
                override fun publish(frames: List<LedgerPublicationFrame>) {
                    publishAttempts.add(Thread.currentThread() to frames.map { it.position })
                    firstPublishEntered.countDown()
                    val (afterPosition, replayThread) = nextReadCompleted.get(5, TimeUnit.SECONDS)
                    assertEquals(opening.logPosition, afterPosition)
                    assertNotSame(owner, replayThread)
                    throw PublicationFailed()
                }
            }

        Executors.newSingleThreadExecutor().use { replayExecutor ->
            ArchiveFundsLedgerPublication(
                source,
                configuration,
                publisher,
                prefetchExecutor = replayExecutor,
                checkActive = { assertSame(owner, Thread.currentThread()) },
            ).use { publication ->
                assertNull(publication.start())
                assertFailsWith<PublicationFailed> { publication.publishNext() }
                assertFailsWith<IllegalStateException> { publication.publishNext() }
            }
        }
        assertEquals(listOf(owner to listOf(opening)), publishAttempts.toList())
        assertNull(committed.resumePosition())

        val restarted = RecordingPublisher(saved = committed.resumePosition())
        ArchiveFundsLedgerPublication(archive(), configuration, restarted).use { publication ->
            assertNull(publication.start())
            assertEquals(reserved, publication.publishThrough(reserved.logPosition))
        }
        assertEquals((1L..33L).toList(), restarted.sent.flatMap { frame -> frame.batches.map { it.sequence } })
    }

    @Test
    fun `리더 위치가 앞서면 발행 중 선행 읽고 빈 결과는 커밋 후 다시 읽는다`() {
        val owner = Thread.currentThread()
        val firstCommitComplete = AtomicBoolean()
        val nextRead = CompletableFuture<Pair<SplitArchiveRead, Thread>>()
        val readRanges = ConcurrentLinkedQueue<Pair<Long, Long>>()
        val underlying = archive()
        val source =
            object : SplitArchiveSource by underlying {
                override fun readThrough(
                    afterPosition: Long,
                    throughPosition: Long,
                    consume: (RecordedApplicationFrame) -> Unit,
                ): SplitArchiveRead {
                    readRanges.add(afterPosition to throughPosition)
                    val page = underlying.readThrough(afterPosition, throughPosition, consume).copy(livePosition = reserved.logPosition)
                    if (afterPosition == opening.logPosition && !firstCommitComplete.get()) {
                        nextRead.complete(page to Thread.currentThread())
                    }
                    return page
                }
            }
        val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, configuration, captureOrderQueryFacts = false)
        val packed =
            frames
                .mapNotNull { input ->
                    val batches = projection.applyLedger(input)
                    if (batches.isEmpty()) return@mapNotNull null
                    val frame = LedgerPublicationFrame(batches)
                    val grouped = batches.size > 1
                    val payload =
                        if (grouped) {
                            val record =
                                checkNotNull(
                                    BenchmarkLedgerFrameCodec.encode(frame, BenchmarkLedgerFrameCodec.LEDGER_TOPIC, "41:42"),
                                )
                            record.value()
                        } else {
                            FundsLedgerBatchCodec.encode(batches.single())
                        }
                    PreencodedLedgerPublicationFrame(lineage, frame.position, frame.firstSequence, frame.canonicalBytes, grouped, payload)
                }.associateBy { it.position.logPosition }
        val cache =
            object : PreencodedArchiveLedger {
                override val prefetchAtFiniteHead = true

                override fun availableThrough(afterPosition: Long): Long =
                    if (afterPosition == 0L || !firstCommitComplete.get()) opening.logPosition else reserved.logPosition

                override fun frame(input: RecordedApplicationFrame): PreencodedLedgerPublicationFrame? = packed[input.position]

                override fun archiveRead(
                    afterPosition: Long,
                    read: SplitArchiveRead,
                ) = Unit

                override fun checkUsable() = Unit

                override fun disable() = Unit

                override fun close() = Unit
            }
        val committed = mutableListOf<LedgerPublicationPosition>()
        val canonicalPublisher = RecordingPublisher()
        Executors.newSingleThreadExecutor().use { replayExecutor ->
            ArchiveFundsLedgerPublication(
                source,
                configuration,
                canonicalPublisher,
                prefetchExecutor = replayExecutor,
                preencoded = cache,
                publishPreencoded = { batch ->
                    assertSame(owner, Thread.currentThread())
                    val position = batch.single().position
                    if (position == opening) {
                        val (speculative, replayThread) = nextRead.get(5, TimeUnit.SECONDS)
                        assertNotSame(owner, replayThread)
                        assertEquals(opening.logPosition, speculative.position)
                        assertTrue(speculative.caughtUp)
                        firstCommitComplete.set(true)
                    }
                    committed.add(position)
                },
            ).use { publication ->
                assertNull(publication.start())
                assertTrue(publication.publishNext())
                assertTrue(publication.publishNext())
                assertFalse(publication.publishNext())
            }
        }
        assertEquals(listOf(opening, reserved), committed)
        assertTrue(canonicalPublisher.sent.isEmpty())
        assertEquals(
            listOf(
                0L to opening.logPosition,
                opening.logPosition to opening.logPosition,
                opening.logPosition to reserved.logPosition,
                reserved.logPosition to reserved.logPosition,
            ),
            readRanges.toList(),
        )
    }

    @Test
    fun `원본 프레임 중간 순번으로 저장된 위치에서는 발행을 시작하지 않는다`() {
        val publisher = RecordingPublisher(saved = LedgerPublicationPosition(reserved.logPosition, 32))
        ArchiveFundsLedgerPublication(archive(), configuration, publisher).use { publication ->
            assertFailsWith<IllegalStateException> { publication.start() }
        }
        assertTrue(publisher.sent.isEmpty())
    }

    private class PublicationFailed : RuntimeException()

    private class RecordingPublisher(
        private val saved: LedgerPublicationPosition? = null,
        private val failAt: LedgerPublicationPosition? = null,
    ) : FundsLedgerPublisher {
        val sent = mutableListOf<LedgerPublicationFrame>()
        val pages = mutableListOf<List<LedgerPublicationPosition>>()

        override fun resumePosition(): LedgerPublicationPosition? = sent.lastOrNull()?.position ?: saved

        override fun publish(frames: List<LedgerPublicationFrame>) {
            val positions = frames.map { it.position }
            if (failAt != null && failAt in positions) throw PublicationFailed()
            pages.add(positions)
            sent.addAll(frames)
        }

        override fun close() = Unit
    }

    private fun archive(): SplitArchiveSource =
        object : SplitArchiveSource {
            override fun read(
                afterPosition: Long,
                consume: (RecordedApplicationFrame) -> Unit,
            ): SplitArchiveRead = readThrough(afterPosition, frames.last().position, consume)

            override fun readThrough(
                afterPosition: Long,
                throughPosition: Long,
                consume: (RecordedApplicationFrame) -> Unit,
            ): SplitArchiveRead {
                val selected = frames.filter { it.position > afterPosition && it.position <= throughPosition }
                selected.forEach(consume)
                val end = selected.lastOrNull()?.position ?: afterPosition
                return SplitArchiveRead(end, caughtUp = end == throughPosition)
            }
        }

    private fun recordedCommands(): List<RecordedApplicationFrame> {
        val codec = SplitOrderDeliveryCodec(inputContractVersion = 2, sharedAdmissionRequests = true)
        val funding = DevelopmentBalanceCommandPayload(OpeningBalance("opening", buyer, quote, Amount(10_000)), "legacy-id", Instant.EPOCH)
        val order = OrderIntent(market.marketId, 1, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(1))
        val orders =
            (1L..32L).map { sequence ->
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(buyer, 0, 1, sequence), order))
            }
        val commands =
            listOf(
                codec.encode(1, SplitOrderDeliveryCommand.InitializeRole(configuration.topologySha256)),
                codec.encode(2, SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(funding))),
                codec.encode(3, SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(buyer, 0, 0))),
                assertNotNull(codec.encodeSharedAdmissionBatch(4, orders, SplitOrderDeliveryCodec.MAX_SHARED_ADMISSION_BYTES)),
            )
        return commands.mapIndexed { index, bytes ->
            RecordedApplicationFrame(bytes, position = 64L * (index + 1), leadershipTermId = 0, clusterSessionId = 1, timestamp = 1_000)
        }
    }

    private fun configuration(): SplitTradingConfiguration {
        val noFees = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO))
        val manifest =
            TradingClusterManifest(
                lineage,
                "ledger-publication-test",
                "0".repeat(64),
                "1".repeat(64),
                1,
                listOf(TradingMarketContext(market, noFees, 0)),
                TradingResourceLimits(),
            )
        return SplitClusterSettings(
            mapOf(
                "SPLIT_INPUT_CONTRACT_VERSION" to "2",
                "EXCHANGE_ORDER_QUERY_SOURCE" to "archive",
                "SPLIT_MATCHING_LINEAGE_HIGH" to "51",
                "SPLIT_MATCHING_LINEAGE_LOW" to "52",
                "SPLIT_OWNERSHIP_EPOCH" to "1",
                "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "1048576",
                "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "1048576",
            ),
        ).configuration(manifest)
    }
}
