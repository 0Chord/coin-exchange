package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.feed.PublicOrderBookWorker
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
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
import com.exchange.core.market.MarketDefinition
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.protocol.dispatch.FundsDispatchLimits
import com.exchange.core.trading.protocol.dispatch.MarketFundsDispatchLimits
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
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArchiveProjectionRecoveryTest {
    private val user = UserId("buyer")
    private val quote = AssetId("QUOTE")
    private val market = MarketDefinition(MarketId("BASE-QUOTE"), AssetId("BASE"), quote, 0)
    private val settings = configuration()
    private val namespace = OrderQueryNamespace(settings.fundsLineage, setOf(market.marketId.value))

    @Test
    fun `진행 조회 뒤 DB가 첫 주문 전으로 돌아가면 양쪽 Archive를 다시 읽고 새 주문까지 한 번씩 저장한다`() {
        withProjection { fixture, worker ->
            fixture.restoreBeforeAdmission()
            fixture.resume.countDown()
            await {
                worker.configurationVerificationFailed ||
                    (worker.verifiedConfigurationVersion == 7L && fixture.feed.progress().admissionThrough == 2L)
            }
            assertFalse(worker.configurationVerificationFailed)
            assertEquals(2, fixture.fundsReads.get())
            assertEquals(2, fixture.matchingReads.get())
            val progress = fixture.feed.progress()
            assertEquals(2L, progress.admissionThrough)
            assertEquals(OrderQueryLifecycle.READY, progress.lifecycle)
            assertEquals(
                OrderQueryLifecycle.READY,
                fixture.query
                    .read(market.marketId.value, "absent")
                    .progress
                    ?.lifecycle,
            )
            assertEquals(3L, fixture.feed.ledgerThrough())
            assertEquals(listOf(1L, 2L), fixture.admissions())
            assertEquals(2L, fixture.receiptCount())
        }
    }

    @Test
    fun `원장 상한을 읽고 대사하기 직전에 DB가 이전 상태로 돌아가도 재생을 다시 시작한다`() {
        duringLedgerCheck({ restoreBeforeAdmission() }) { fixture, worker ->
            await { worker.configurationVerificationFailed || worker.verifiedConfigurationVersion == 7L }
            assertFalse(worker.configurationVerificationFailed)
            assertEquals(2, fixture.fundsReads.get())
            assertEquals(2, fixture.matchingReads.get())
            assertEquals(OrderQueryLifecycle.READY, fixture.feed.progress().lifecycle)
            assertEquals(2L, fixture.feed.ledgerThrough())
            assertEquals(listOf(1L), fixture.admissions())
            assertEquals(1L, fixture.receiptCount())
        }
    }

    @Test
    fun `원장 상한이 같은데 중간 분개가 사라진 경우 차단하고 재생으로 덮어쓰지 않는다`() {
        duringLedgerCheck({ removeFirstBatch() }) { fixture, worker ->
            await { worker.configurationVerificationFailed && fixture.feed.progress().lifecycle == OrderQueryLifecycle.BLOCKED }
            assertNull(worker.verifiedConfigurationVersion)
            assertEquals(1, fixture.fundsReads.get())
            assertEquals(2L, fixture.feed.ledgerThrough())
        }
    }

    private fun duringLedgerCheck(
        beforeCheck: Fixture.() -> Unit,
        verify: (Fixture, ArchiveOrderQueryFeedWorker) -> Unit,
    ) {
        OrderQueryTestDatabase().use { database ->
            val fixture = Fixture(database.jdbc(), sendSecond = false)
            fixture.resume.countDown()
            val calls = AtomicInteger()
            val store =
                object : OrderQueryFeedStore by fixture.feed {
                    override fun verifyLedgerPrefix(through: Long) {
                        if (through == 2L && calls.incrementAndGet() == 1) fixture.beforeCheck()
                        fixture.feed.verifyLedgerPrefix(through)
                    }
                }
            worker(fixture, store).use { worker ->
                verify(fixture, worker)
                assertTrue(calls.get() > 0)
            }
        }
    }

    @Test
    fun `같은 순번에서 다시 초기화된 조회 DB도 대사를 마쳐야 준비 상태로 돌아온다`() {
        withProjection(sendSecond = false) { fixture, worker ->
            assertEquals(7L, worker.verifiedConfigurationVersion)
            fixture.anotherFeed().suspendProjection()
            assertEquals(OrderQueryLifecycle.INITIALIZING, fixture.feed.progress().lifecycle)
            fixture.resume.countDown()
            await {
                worker.configurationVerificationFailed ||
                    (fixture.feed.progress().lifecycle == OrderQueryLifecycle.READY && worker.verifiedConfigurationVersion == 7L)
            }
            assertFalse(worker.configurationVerificationFailed)
            assertEquals(7L, worker.verifiedConfigurationVersion)
            assertEquals(1L, fixture.receiptCount())
        }
    }

    @Test
    fun `진행 순번이 같아도 다른 WAS가 차단하면 검증 완료를 철회하고 처음 사유를 보존한다`() {
        withProjection(sendSecond = false) { fixture, worker ->
            assertEquals(7L, worker.verifiedConfigurationVersion)
            fixture.anotherFeed().block("원문 충돌")
            fixture.resume.countDown()
            await { worker.configurationVerificationFailed && worker.verifiedConfigurationVersion == null }
            assertEquals(OrderQueryLifecycle.BLOCKED, fixture.feed.progress().lifecycle)
            assertEquals("원문 충돌", fixture.blockReason())
            assertEquals(1, fixture.fundsReads.get())
        }
    }

    @Test
    fun `새 구성을 적용하면 기존 접수 원문과 원장 순번을 보존하고 추가 마켓 조회를 연다`() {
        OrderQueryTestDatabase().use { database ->
            val fixture = Fixture(database.jdbc(), sendSecond = false)
            val next = successor()
            val target = AtomicReference(settings)
            val activation = SplitOrderDeliveryCommand.ActivateMarkets(settings.topologySha256, next.topologySha256)
            val payload = SplitOrderDeliveryCodec(2).encode(10L, activation)
            val activated = RecordedApplicationFrame(payload, 384L, 0, 1, 1_793_664_000_010L)
            val admitted = fundsLog().take(4)

            fun source(log: List<RecordedApplicationFrame>) =
                SplitArchiveSource { after, consume ->
                    val available = if (target.get() === next) log + activated else log
                    available.filter { it.position > after }.forEach(consume)
                    SplitArchiveRead(available.last().position, true)
                }
            val matching = source(admitted.take(1))
            val feed =
                ArchiveOrderQueryFeedWorker(
                    fixture.feed,
                    namespace,
                    "archive",
                    settings,
                    source(admitted),
                    mapOf(settings.matchingLineage to matching),
                    currentConfiguration = target::get,
                )
            feed.use {
                PublicOrderBookWorker(settings, { matching }, currentConfiguration = target::get).use { book ->
                    book.start()
                    await { feed.verifiedConfigurationVersion == 7L && book.read().asOfMatchingResultSequence == 0L }
                    fixture.feed.publishCatalogIfCurrent(settings.topologySha256, namespace.markets, mapOf("BASE" to 0, "QUOTE" to 0)) {}
                    target.set(next)
                    await { feed.configurationVerificationFailed || feed.verifiedConfigurationVersion == 8L }
                    assertFalse(feed.configurationVerificationFailed)
                    assertEquals(setOf("BASE-QUOTE", "NEW-QUOTE"), namespace.markets)
                    assertEquals(0L, fixture.feed.progress().matchingThrough["NEW-QUOTE"])
                    assertEquals(2L, fixture.feed.ledgerThrough())
                    assertEquals(listOf(1L), fixture.admissions())
                    assertEquals(1L, fixture.receiptCount())
                    await { book.markets == namespace.markets && book.read("NEW-QUOTE").asOfMatchingResultSequence == 0L }
                    assertEquals(0L, book.read("BASE-QUOTE").asOfMatchingResultSequence)
                }
            }
        }
    }

    private fun successor(): SplitTradingConfiguration {
        val old = settings.topology.fundsManifest
        val next = MarketDefinition(MarketId("NEW-QUOTE"), AssetId("NEW"), quote, 0)
        val contexts = old.markets + TradingMarketContext(next, old.markets.single().feePolicySnapshot, 1)
        val epochs = contexts.associate { it.market.marketId to 1L }
        val manifest =
            TradingClusterManifest(
                old.lineage,
                old.algorithmId,
                old.executionArtifactSha256,
                old.schemaSha256,
                8,
                contexts,
                old.limits,
                old.configurationMarkets + (8L to epochs.keys),
                mapOf(quote to 0),
            )
        val matching = settings.matchingLineage
        val limits = settings.dispatchLimits
        return SplitTradingConfiguration(
            TradingRoleTopology(manifest, epochs.keys.map { TradingMarketAssignment(it, matching, 1) }),
            TradingRoleDeclaration(TradingServiceRole.FUNDS, old.lineage, 8, contexts, epochs),
            TradingRoleDeclaration(TradingServiceRole.MATCHING, matching, 8, contexts, epochs),
            dispatchLimits =
                FundsDispatchLimits(
                    epochs.keys.associateWith { limits.marketLimits.values.single() },
                    maxDispatchBytes = limits.maxDispatchBytes,
                    maxActiveBytes = limits.maxActiveBytes,
                ),
            inputContractVersion = 2,
            archiveQueryEnabled = true,
            previousConfiguration = settings,
        )
    }

    private fun withProjection(
        sendSecond: Boolean = true,
        verify: (Fixture, ArchiveOrderQueryFeedWorker) -> Unit,
    ) {
        OrderQueryTestDatabase().use { database ->
            val fixture = Fixture(database.jdbc(), sendSecond)
            worker(fixture, fixture.feed).use { worker ->
                try {
                    assertTrue(fixture.afterFirst.await(10, TimeUnit.SECONDS))
                    assertEquals(1L, fixture.feed.progress().admissionThrough)
                    verify(fixture, worker)
                } finally {
                    fixture.resume.countDown()
                }
            }
        }
    }

    private fun worker(
        fixture: Fixture,
        store: OrderQueryFeedStore,
    ) = ArchiveOrderQueryFeedWorker(
        store,
        namespace,
        "archive",
        settings,
        fixture.funds,
        mapOf(settings.matchingLineage to fixture.matching),
    )

    private inner class Fixture(
        private val jdbc: JdbcTemplate,
        sendSecond: Boolean,
    ) {
        private val dataSource = checkNotNull(jdbc.dataSource)
        private val named = NamedParameterJdbcTemplate(jdbc)
        private val transactions = DataSourceTransactionManager(dataSource)
        val query = PostgresOrderQueryStore(namespace, named, transactions)
        val feed = PostgresOrderQueryFeedStore(query, named)
        val afterFirst = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val fundsReads = AtomicInteger()
        val matchingReads = AtomicInteger()
        private val log = fundsLog()

        init {
            Flyway
                .configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate()
        }

        fun anotherFeed() = PostgresOrderQueryFeedStore(PostgresOrderQueryStore(namespace, named, transactions), named)

        fun removeFirstBatch() {
            check(jdbc.update("delete from order_query.funds_ledger_batch where sequence = 1") == 1)
        }

        val funds =
            SplitArchiveSource { after, consume ->
                if (after == 0L) fundsReads.incrementAndGet()
                if (after == 256L && afterFirst.count > 0) {
                    afterFirst.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                }
                val end = if (sendSecond && resume.count == 0L) 320L else 256L
                log.filter { it.position > after && it.position <= end }.forEach(consume)
                SplitArchiveRead(end, true)
            }
        val matching =
            SplitArchiveSource { after, consume ->
                if (after == 0L) {
                    matchingReads.incrementAndGet()
                    consume(log.first())
                }
                SplitArchiveRead(64L, true)
            }

        fun restoreBeforeAdmission() {
            TransactionTemplate(transactions).executeWithoutResult {
                jdbc.queryForObject("select applied_revision from order_query.query_progress for update", Long::class.java)
                jdbc.update("delete from order_query.source_receipt")
                jdbc.update("delete from order_query.order_record")
                jdbc.update("delete from order_query.applied_batch")
                jdbc.update("delete from order_query.funds_ledger_batch where sequence > 1")
                jdbc.update("update order_query.feed_consumer set admission_through = 0")
                jdbc.update(
                    "update order_query.query_progress set applied_revision = 0, observed_revision = 0, covered_admission_sequence = 0",
                )
            }
        }

        fun admissions() =
            jdbc.queryForList("select admission_sequence from order_query.order_record order by admission_sequence", Long::class.java)

        fun receiptCount() = jdbc.queryForObject("select count(*) from order_query.source_receipt", Long::class.java)

        fun blockReason() = jdbc.queryForObject("select blocked_reason from order_query.feed_consumer", String::class.java)
    }

    private fun fundsLog(): List<RecordedApplicationFrame> {
        val codec = SplitOrderDeliveryCodec(2)
        val opening = OpeningBalance("opening", user, quote, Amount(1_000))
        val funding = DevelopmentBalanceCommandPayload(opening, "unused-legacy-id", Instant.EPOCH)
        val intent = OrderIntent(market.marketId, 7, Side.BUY, OrderType.LIMIT, TimeInForce.GTC, Price(100), Quantity(1))
        val commands =
            listOf(
                SplitOrderDeliveryCommand.InitializeRole(settings.topologySha256),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Funding(funding)),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Rotate(user, 0, 0)),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(user, 0, 1, 1), intent)),
                SplitOrderDeliveryCommand.Control(BoundedTradingCommand.Admit(RequestToken(user, 0, 1, 2), intent)),
            )
        return commands.mapIndexed { i, command ->
            RecordedApplicationFrame(codec.encode(i + 1L, command), 64L * (i + 1), 0, 1, 1_793_664_000_000L)
        }
    }

    private fun configuration(): SplitTradingConfiguration {
        val rates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO)
        val context = TradingMarketContext(market, TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, rates), 0)
        val manifest =
            TradingClusterManifest(
                ClusterLineage(10, 11),
                "archive-recovery",
                "0".repeat(64),
                "1".repeat(64),
                7,
                listOf(context),
                TradingResourceLimits(),
            )
        val matching = ClusterLineage(20, 21)
        return SplitTradingConfiguration(
            TradingRoleTopology(manifest, listOf(TradingMarketAssignment(market.marketId, matching, 1))),
            TradingRoleDeclaration(TradingServiceRole.FUNDS, manifest.lineage, 7, listOf(context), mapOf(market.marketId to 1)),
            TradingRoleDeclaration(TradingServiceRole.MATCHING, matching, 7, listOf(context), mapOf(market.marketId to 1)),
            dispatchLimits =
                FundsDispatchLimits(
                    mapOf(market.marketId to MarketFundsDispatchLimits(maxDispatchBytes = 1_048_576, maxActiveBytes = 1_048_576)),
                    maxDispatchBytes = 1_048_576,
                    maxActiveBytes = 1_048_576,
                ),
            inputContractVersion = 2,
            archiveQueryEnabled = true,
        )
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Archive 검증 상태가 바뀌지 않았습니다" }
            Thread.sleep(10)
        }
    }
}
