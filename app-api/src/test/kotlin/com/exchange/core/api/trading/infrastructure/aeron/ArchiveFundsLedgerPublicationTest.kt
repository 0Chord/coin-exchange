package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.application.port.FundsLedgerPublisher
import com.exchange.core.api.trading.application.port.LedgerPublicationFrame
import com.exchange.core.api.trading.application.port.LedgerPublicationPosition
import com.exchange.core.api.trading.infrastructure.codec.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.SplitOrderDeliveryCommand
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
import com.exchange.core.ledger.LedgerPosting
import com.exchange.core.ledger.LedgerPostingSide
import com.exchange.core.ledger.LedgerTransactionType
import com.exchange.core.ledger.OpeningBalance
import com.exchange.core.order.MarketDefinition
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.ClusterLineage
import com.exchange.core.trading.OrderIntent
import com.exchange.core.trading.RequestToken
import com.exchange.core.trading.TradingClusterManifest
import com.exchange.core.trading.TradingMarketContext
import com.exchange.core.trading.TradingResourceLimits
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun `예약 발행에 실패하면 같은 작업을 재사용할 수 없고 새 작업은 입금을 건너뛰고 예약부터 발행한다`() {
        val interrupted = RecordingPublisher(failAt = reserved)
        ArchiveFundsLedgerPublication(archive(), configuration, interrupted).use { publication ->
            publication.start()
            assertFailsWith<PublicationFailed> { publication.publishThrough(reserved.logPosition) }
            assertFailsWith<IllegalStateException> { publication.publishNext() }
        }
        assertEquals(listOf(opening), interrupted.sent.map { it.position })

        val restart = RecordingPublisher(saved = interrupted.resumePosition())
        ArchiveFundsLedgerPublication(archive(), configuration, restart).use { publication ->
            assertEquals(opening, publication.start())
            assertTrue(restart.sent.isEmpty())
            assertEquals(reserved, publication.publishThrough(reserved.logPosition))
        }
        assertEquals(listOf(reserved), restart.sent.map { it.position })
        val reservations = restart.sent.single().batches
        assertEquals((2L..33L).toList(), reservations.map { it.sequence })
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

        override fun resumePosition(): LedgerPublicationPosition? = sent.lastOrNull()?.position ?: saved

        override fun publish(frame: LedgerPublicationFrame) {
            if (frame.position == failAt) throw PublicationFailed()
            sent.add(frame)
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
        return splitTradingConfiguration(
            manifest,
            mapOf(
                "SPLIT_INPUT_CONTRACT_VERSION" to "2",
                "EXCHANGE_ORDER_QUERY_SOURCE" to "archive",
                "SPLIT_MATCHING_LINEAGE_HIGH" to "51",
                "SPLIT_MATCHING_LINEAGE_LOW" to "52",
                "SPLIT_OWNERSHIP_EPOCH" to "1",
                "SPLIT_MAX_FUNDS_DISPATCH_BYTES" to "1048576",
                "SPLIT_MAX_FUNDS_ACTIVE_BYTES" to "1048576",
            ),
        )
    }
}
