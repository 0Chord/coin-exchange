package com.exchange.core.api.trading.infrastructure.persistence

import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionRecord
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource
import com.exchange.core.api.ledger.stream.application.port.LedgerIngestionPositionChangedException
import com.exchange.core.api.ledger.stream.application.port.LedgerIngestionStoreUnavailableException
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryUseCaseImpl
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.OrderQueryFreshness
import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryMarketActivation
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.model.fill.OrderChargedFee
import com.exchange.core.api.trading.application.model.fill.OrderFillCursor
import com.exchange.core.api.trading.application.model.fill.OrderFillQuerySnapshot
import com.exchange.core.api.trading.application.model.fill.OrderFillRole
import com.exchange.core.api.trading.application.model.fill.OrderFillSettlementStatus
import com.exchange.core.api.trading.application.model.order.OrderQueryFinancialStatus
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.model.order.OrderQueryOrderState
import com.exchange.core.api.trading.application.port.ArchivePositionRegressedException
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryOriginsPendingException
import com.exchange.core.api.trading.application.port.OrderQueryStore
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCommand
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
import com.exchange.core.fee.TradingFeeReserveCalculator
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide.CREDIT
import com.exchange.core.ledger.transaction.LedgerPostingSide.DEBIT
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.matching.event.TradeExecuted
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.OrderReservationCalculator
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.matching.ReservedMatchingState
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import com.exchange.core.trading.protocol.dispatch.FundsCancelDispatch
import com.exchange.core.trading.protocol.dispatch.FundsDispatchStream
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.protocol.result.SettledTrade
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.topology.TradingResourceLimits
import com.exchange.core.trading.request.topology.TradingRoleDeclaration
import com.exchange.core.trading.request.topology.TradingRoleTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.aop.framework.ProxyFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresOrderQueryFeedStoreTest {
    private val database = PostgreSQLContainer("postgres:16-alpine")
    private val identities = AtomicLong(1_000)
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var migratedFillFixture: Fixture
    private lateinit var migratedLedgerFixture: Fixture
    private lateinit var migratedBalanceFixture: Fixture

    @BeforeAll
    fun start() {
        database.start()
        jdbc = NamedParameterJdbcTemplate(dataSource())
        val migrations = Flyway.configure().dataSource(dataSource()).locations("classpath:db/migration")
        migrations.target("12").load().migrate()
        migratedFillFixture = storeFillHistoryBeforeUpgrade()
        migrations.target("15").load().migrate()
        migratedLedgerFixture = fixture()
        migratedBalanceFixture = fixture(supportedOnlyA = true)
        for (fixture in listOf(migratedLedgerFixture, migratedBalanceFixture)) {
            // V15 시점의 저장 경로로 V22에 추가된 Kafka 소유권 검사 전에 기존 데이터를 만든다.
            fixture.query.database.withTransaction {
                fixture.query.database.lockedProgress()
                fixture.feed.ledger.writeLedgerPageWithLock(listOf(fixture.ledgerBatch(1)), fixture.feed.ledger.readLedgerHead())
            }
        }
        // 이전 실행 버전의 LIMIT JSON에는 시장가 필드가 없었다. 그 형식을 실제 migration에 넘긴다.
        jdbc.jdbcTemplate.execute(
            """
            update order_query.order_record set record_payload = record_payload -
                array['quoteBudget', 'executedQuoteAmount', 'actualFee', 'unusedQuoteBudget', 'terminationReason', 'referencePrice'];
            update order_query.applied_batch b set batch_payload = jsonb_set(b.batch_payload, '{records}',
                coalesce((select jsonb_agg(item.record -
                    array['quoteBudget', 'executedQuoteAmount', 'actualFee', 'unusedQuoteBudget', 'terminationReason', 'referencePrice']
                    order by item.position)
                    from jsonb_array_elements(b.batch_payload -> 'records') with ordinality as item(record, position)), '[]'::jsonb));
            update order_query.feed_consumer c set configuration_payload = jsonb_set(c.configuration_payload, '{contexts}',
                (select jsonb_object_agg(entry.key, jsonb_set(entry.value, '{market}',
                    (entry.value -> 'market') - 'marketOrderProtectionBps'))
                from jsonb_each(c.configuration_payload -> 'contexts') as entry(key, value)));
            """.trimIndent(),
        )
        migrations.target(MigrationVersion.LATEST).load().migrate()
    }

    @AfterAll
    fun stop() = database.stop()

    @Test
    fun `조회 인덱스 추가 뒤 기존 원문에서 같은 결과의 체결을 순서대로 조회한다`() {
        val f = migratedFillFixture.reopen()
        val firstMaker = f.input(1, side = Side.SELL, quantity = 1)
        val secondMaker = f.input(2, side = Side.SELL)
        val taker = f.input(3, quantity = 2)
        val progressBeforeRead = f.feed.progress()

        val waiting =
            OrderQueryUseCaseImpl(f.query).getFills(
                taker.order.marketId.value,
                taker.order.orderId.value,
                minAdmissionSequence = 4,
                limit = 1,
                after = null,
            )
        assertEquals(OrderQueryCode.QUERY_CATCHING_UP, waiting.code)

        val firstPage = f.readFills(taker, limit = 1)
        val first = firstPage.fills.single()
        val next = assertNotNull(firstPage.nextCursor)
        assertEquals(3L, next.resultSequence)
        assertEquals(OrderFillRole.TAKER, first.role)
        assertEquals(OrderFillSettlementStatus.COMPLETED, first.settlementStatus)
        assertEquals(100L, first.price)
        assertEquals(1L, first.quantity)
        val makerFee = OrderChargedFee(amount = "1", assetId = "QUOTE")
        val takerFee = OrderChargedFee(amount = "2", assetId = "QUOTE")
        val total = OrderChargedFee(amount = "4", assetId = "QUOTE")
        assertEquals(takerFee, first.chargedFee)
        assertEquals(total, firstPage.settledFeeTotal)
        val makerPage = f.readFills(firstMaker)
        assertEquals(first.copy(role = OrderFillRole.MAKER, chargedFee = makerFee), makerPage.fills.single())
        assertEquals(makerFee, makerPage.settledFeeTotal)

        val secondPage = f.readFills(taker, limit = 1, after = next)
        val second = secondPage.fills.single()
        assertNull(secondPage.nextCursor)
        assertEquals(OrderFillRole.TAKER, second.role)
        assertEquals(OrderFillSettlementStatus.COMPLETED, second.settlementStatus)
        assertEquals(100L, second.price)
        assertEquals(1L, second.quantity)
        assertEquals(takerFee, second.chargedFee)
        assertEquals(total, secondPage.settledFeeTotal)
        val cancelledMakerPage = f.readFills(secondMaker)
        assertEquals(OrderQueryOrderState.CANCELLED, cancelledMakerPage.order.record?.state)
        assertEquals(second.copy(role = OrderFillRole.MAKER, chargedFee = makerFee), cancelledMakerPage.fills.single())
        assertEquals(makerFee, cancelledMakerPage.settledFeeTotal)
        val allFills = f.readFills(taker)
        assertEquals(listOf(first, second), allFills.fills)
        assertEquals(total, allFills.settledFeeTotal)

        val ledgerIds =
            jdbc.queryForList(
                "select settlement_id from order_query.settlement_transaction where namespace = :namespace order by engine_sequence",
                f.parameters,
                String::class.java,
            )
        assertEquals(2, ledgerIds.distinct().size)
        assertEquals(ledgerIds, listOf(first.tradeId, second.tradeId))
        assertEquals(progressBeforeRead, f.feed.progress())
    }

    @Test
    fun `기존 매칭 범위보다 앞서 저장된 체결은 조회에 반영된 뒤 합계에 들어간다`() {
        val f = fixture(settlementEnabled = true, fees = MakerTakerFeeRates(FeeRate(10_000), FeeRate(20_000)))
        val firstMaker = f.input(1, side = Side.SELL, quantity = 1)
        val buy = f.input(2, quantity = 4)
        f.admit(firstMaker)
        val resting = assertNotNull(f.owner.apply(firstMaker).result)
        f.match(resting)
        f.feed.applySettlement(f.settlement(resting))
        f.admit(buy)
        val partial = assertNotNull(f.owner.apply(buy).result)
        f.match(partial)
        f.feed.applySettlement(f.settlement(partial, makerFee = 1, takerFee = 2))
        f.verify(admissions = 2, resultsA = 2)

        val followUpSale = f.input(3, side = Side.SELL, quantity = 2)
        f.admit(followUpSale)
        val followUpMatch = assertNotNull(f.owner.apply(followUpSale).result)
        f.feed.applySettlement(f.settlement(followUpMatch, makerFee = 2, takerFee = 4))
        val beforeProjection = f.readFills(buy)
        assertEquals(1, beforeProjection.fills.size)
        assertEquals(OrderChargedFee(amount = "2", assetId = "QUOTE"), beforeProjection.settledFeeTotal)
        val pendingSale = f.readFills(followUpSale)
        assertTrue(pendingSale.fills.isEmpty())
        assertNull(pendingSale.settledFeeTotal)

        f.match(followUpMatch)
        val firstPage = f.readFills(buy, limit = 1)
        assertNotNull(firstPage.nextCursor)
        assertEquals(OrderChargedFee(amount = "4", assetId = "QUOTE"), firstPage.settledFeeTotal)
        assertEquals(OrderChargedFee(amount = "4", assetId = "QUOTE"), f.readFills(followUpSale).settledFeeTotal)

        val lastSale = f.input(4, side = Side.SELL, quantity = 1)
        f.admit(lastSale)
        val lastMatch = assertNotNull(f.owner.apply(lastSale).result)
        f.match(lastMatch)
        val withPendingFill = f.readFills(buy)
        assertEquals(3, withPendingFill.fills.size)
        assertEquals(OrderFillSettlementStatus.PENDING, withPendingFill.fills.last().settlementStatus)
        assertEquals(firstPage.settledFeeTotal, withPendingFill.settledFeeTotal)

        val resultParameters = f.parameters + ("result" to followUpMatch.resultSequence)
        val transaction = TransactionTemplate(DataSourceTransactionManager(requireNotNull(jdbc.jdbcTemplate.dataSource)))
        transaction.executeWithoutResult { status ->
            val removed =
                jdbc.update(
                    """
                    delete from order_query.applied_batch b
                    using order_query.source_receipt r
                    where b.namespace = r.namespace and b.first_revision = r.first_revision
                        and r.namespace = :namespace and r.source_kind = 'MATCHING' and r.source_sequence = :result
                    """.trimIndent(),
                    resultParameters,
                )
            assertEquals(1, removed)
            assertFailsWith<OrderQueryInconsistentException> { f.readFills(buy, limit = 1) }
            status.setRollbackOnly()
        }
        transaction.executeWithoutResult { status ->
            val removed =
                jdbc.update(
                    """
                    delete from order_query.source_receipt
                    where namespace = :namespace and source_kind = 'MATCHING' and source_sequence = :result
                    """.trimIndent(),
                    resultParameters,
                )
            assertEquals(1, removed)
            assertFailsWith<OrderQueryInconsistentException> { f.readFills(buy, limit = 1) }
            status.setRollbackOnly()
        }
        assertEquals(firstPage.settledFeeTotal, f.readFills(buy, limit = 1).settledFeeTotal)

        val followUpTrade = followUpMatch.events.filterIsInstance<TradeExecuted>().single()
        val tradeId = TradingIdentifiers.settlement(f.namespace.fundsLineage, f.a.ordinal, followUpTrade.engineSequence)
        val parameters = f.parameters + ("tradeId" to tradeId)
        jdbc.update("delete from order_query.settlement_posting where namespace = :namespace and settlement_id = :tradeId", parameters)
        jdbc.update("delete from order_query.settlement_transaction where namespace = :namespace and settlement_id = :tradeId", parameters)
        // 세 번째 체결이 정산 대기 중이어도 저장 순번에 포함된 두 번째 체결은 합계에 필요하다.
        assertFailsWith<OrderQueryInconsistentException> { f.readFills(buy, limit = 1) }
    }

    @Test
    fun `한 사용자의 별도 주문 사이에서 페이지 밖 정산 귀속이 바뀌면 합계를 거절한다`() {
        val f = fixture(settlementEnabled = true, fees = MakerTakerFeeRates(FeeRate(10_000), FeeRate(20_000)))
        val owner = UserId("same-buyer")
        val firstSale = f.input(1, side = Side.SELL, quantity = 1)
        val firstBuy = f.input(2, quantity = 2, userId = owner)
        val otherBuy = f.input(3, quantity = 1, userId = owner)
        for (order in listOf(firstSale, firstBuy, otherBuy)) {
            f.admit(order)
            val result = assertNotNull(f.owner.apply(order).result)
            f.match(result)
            f.feed.applySettlement(f.settlement(result, makerFee = 1, takerFee = 2))
        }

        val crossingSale = f.input(4, side = Side.SELL, quantity = 2)
        f.admit(crossingSale)
        val crossed = assertNotNull(f.owner.apply(crossingSale).result)
        f.match(crossed)
        val firstFeeFact = f.settlement(crossed, makerFee = 1, takerFee = 2)
        val otherFeeFact = f.settlement(crossed, makerFee = 2, takerFee = 2)
        val firstFill = firstFeeFact.fills.single { it.trade.makerOrderId == firstBuy.order.orderId }
        val otherFill = otherFeeFact.fills.single { it.trade.makerOrderId == otherBuy.order.orderId }
        assertEquals(1L, firstFill.trade.quantity.value)
        assertEquals(1L, otherFill.trade.quantity.value)
        f.feed.applySettlement(SettlementFact(crossed.stream, crossed.resultSequence, listOf(firstFill, otherFill)))
        f.verify(admissions = 4, resultsA = 4)

        val firstPage = f.readFills(firstBuy, limit = 1)
        assertEquals(OrderFillRole.TAKER, firstPage.fills.single().role)
        assertNotNull(firstPage.nextCursor)
        assertEquals(OrderChargedFee(amount = "3", assetId = "QUOTE"), firstPage.settledFeeTotal)
        assertEquals(OrderChargedFee(amount = "2", assetId = "QUOTE"), f.readFills(otherBuy).settledFeeTotal)

        val exchangedOrders =
            jdbc.update(
                """
                update order_query.settlement_transaction
                set maker_order_id = case when maker_order_id = :firstBuy then :otherBuy else :firstBuy end
                where namespace = :namespace and result_sequence = :resultSequence
                    and maker_order_id in (:firstBuy, :otherBuy)
                """.trimIndent(),
                f.parameters +
                    mapOf(
                        "firstBuy" to firstBuy.order.orderId.value,
                        "otherBuy" to otherBuy.order.orderId.value,
                        "resultSequence" to crossed.resultSequence,
                    ),
            )
        assertEquals(2, exchangedOrders)
        // 두 정산의 사용자·수량은 같으므로 체결별 원본에서 주문 귀속을 대조해야 한다.
        assertFailsWith<OrderQueryInconsistentException> { f.readFills(firstBuy, limit = 1) }
    }

    @Test
    fun `체결 조회는 외부 트랜잭션과 분리되어 저장 전 시점을 유지한다`() {
        val f = fixture(settlementEnabled = true)
        val maker = f.input(1, side = Side.SELL, quantity = 1)
        val taker = f.input(2, quantity = 1)
        f.admit(maker)
        f.admit(taker)
        val resting = assertNotNull(f.owner.apply(maker).result)
        val matched = assertNotNull(f.owner.apply(taker).result)
        f.match(resting)
        f.match(matched)
        f.feed.applySettlement(f.settlement(resting))
        f.verify(2, 2)

        val transactionManager = DataSourceTransactionManager(requireNotNull(jdbc.jdbcTemplate.dataSource))
        val outerTransaction =
            TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }
        val settlement = f.settlement(matched)
        val marketId = taker.order.marketId.value
        val orderId = taker.order.orderId.value
        val settings =
            """
            select pg_backend_pid() as backend, current_setting('transaction_isolation') as isolation,
                current_setting('transaction_read_only') as read_only
            """.trimIndent()

        fun advisedQuery(store: OrderQueryStore): OrderQueryUseCase {
            val advice =
                TransactionInterceptor().apply {
                    setTransactionManager(transactionManager)
                    setTransactionAttributeSource(AnnotationTransactionAttributeSource())
                }
            val factory = ProxyFactory(OrderQueryUseCaseImpl(store))
            factory.addAdvice(advice)
            return factory.proxy as OrderQueryUseCase
        }

        val firstRead =
            outerTransaction.execute {
                val before = jdbc.jdbcTemplate.queryForMap(settings)
                assertEquals("read committed", before["isolation"])
                val observedStore =
                    object : OrderQueryStore by f.query {
                        override fun readFills(
                            marketId: String,
                            orderId: String,
                            minAdmissionSequence: Long,
                            limit: Int,
                            after: OrderFillCursor?,
                        ): OrderFillQuerySnapshot {
                            val active = jdbc.jdbcTemplate.queryForMap(settings)
                            assertEquals("repeatable read", active["isolation"])
                            assertEquals("on", active["read_only"])
                            assertNotEquals(before["backend"], active["backend"])
                            // 정산 저장 전에 읽기 시점을 잡고, 다른 연결에서 정산을 커밋한다.
                            assertEquals(0L, f.settlementTransactionCount())
                            Executors.newSingleThreadExecutor().use { writer ->
                                val task = writer.submit(Callable { f.feed.applySettlement(settlement) })
                                assertEquals(matched.resultSequence, task.get(10, TimeUnit.SECONDS))
                            }
                            return f.query.readFills(marketId, orderId, minAdmissionSequence, limit, after)
                        }
                    }
                val useCase = advisedQuery(observedStore)
                val result = useCase.getFills(marketId, orderId, minAdmissionSequence = 0, limit = 50, after = null)
                assertEquals(before, jdbc.jdbcTemplate.queryForMap(settings))
                assertEquals(OrderQueryCode.ORDER_FOUND, result.code)
                assertNull(result.settledFeeTotal)
                result.fills.single()
            }
        val pending = assertNotNull(firstRead)
        assertEquals(OrderFillSettlementStatus.PENDING, pending.settlementStatus)
        assertNull(pending.chargedFee)

        val useCase = advisedQuery(f.query)
        val afterCommit = useCase.getFills(marketId, orderId, minAdmissionSequence = 0, limit = 50, after = null)
        assertEquals(OrderQueryCode.ORDER_FOUND, afterCommit.code)
        val zero = OrderChargedFee(amount = "0", assetId = "QUOTE")
        assertEquals(pending.copy(settlementStatus = OrderFillSettlementStatus.COMPLETED, chargedFee = zero), afterCommit.fills.single())
        assertEquals(zero, afterCommit.settledFeeTotal)
    }

    @Test
    fun `정산 저장 순번이 체결을 포함하면 누락되거나 다른 정산 행을 거절한다`() {
        val f = fixture(settlementEnabled = true)
        val maker = f.input(1, side = Side.SELL, quantity = 1)
        val taker = f.input(2, quantity = 1)
        f.admit(maker)
        f.admit(taker)
        val resting = assertNotNull(f.owner.apply(maker).result)
        val matched = assertNotNull(f.owner.apply(taker).result)
        f.match(resting)
        f.match(matched)
        f.feed.applySettlement(f.settlement(resting))
        f.verify(2, 2)
        val pendingFill = f.readFills(taker).fills.single()
        assertEquals(OrderFillSettlementStatus.PENDING, pendingFill.settlementStatus)

        val settlement = f.settlement(matched)
        f.feed.applySettlement(settlement)
        val completed = f.readFills(taker).fills.single()
        assertEquals(OrderFillSettlementStatus.COMPLETED, completed.settlementStatus)
        val changeCursor = "update order_query.feed_stream set settlement_through = :through where namespace = :namespace"
        jdbc.update(changeCursor, f.parameters + ("through" to 1L))
        assertFailsWith<OrderQueryInconsistentException> { f.readFills(taker) }
        jdbc.update(changeCursor, f.parameters + ("through" to 2L))
        jdbc.update(
            "update order_query.settlement_transaction set source_event_id = 'incorrect-source' where namespace = :namespace",
            f.parameters,
        )
        assertFailsWith<OrderQueryInconsistentException> { f.readFills(taker) }
        val settledTrade = settlement.fills.single()
        jdbc.update(
            "update order_query.settlement_transaction set source_event_id = :sourceEventId where namespace = :namespace",
            f.parameters + ("sourceEventId" to settledTrade.transaction.sourceEventId),
        )
        val changeAsset = "update order_query.settlement_transaction set quote_asset_id = :asset where namespace = :namespace"
        jdbc.update(changeAsset, f.parameters + ("asset" to "WRONG"))
        assertFailsWith<OrderQueryInconsistentException> { f.readFills(taker) }
        jdbc.update(changeAsset, f.parameters + ("asset" to "QUOTE"))
        jdbc.update("update order_query.settlement_transaction set quantity = 2 where namespace = :namespace", f.parameters)
        assertFailsWith<OrderQueryInconsistentException> { f.readFills(taker) }
        jdbc.update("delete from order_query.settlement_posting where namespace = :namespace", f.parameters)
        jdbc.update("delete from order_query.settlement_transaction where namespace = :namespace", f.parameters)
        assertFailsWith<OrderQueryInconsistentException> { f.readFills(taker) }
    }

    @Test
    fun `정산 저장을 사용하지 않는 계보는 주문 조회를 제공하고 체결 조회 근거는 준비되지 않는다`() {
        val f = fixture()
        val maker = f.input(1, side = Side.SELL, quantity = 1)
        val taker = f.input(2, quantity = 1)
        f.admit(maker)
        f.admit(taker)
        f.match(assertNotNull(f.owner.apply(maker).result))
        f.match(assertNotNull(f.owner.apply(taker).result))
        f.verify(2, 2)

        val useCase = OrderQueryUseCaseImpl(f.query)
        val marketId = taker.order.marketId.value
        val orderId = taker.order.orderId.value
        val order = useCase.get(marketId, orderId)
        assertEquals(OrderQueryCode.ORDER_FOUND, order.code)
        assertEquals(OrderQueryOrderState.FILLED, order.record?.state)
        val fills = useCase.getFills(marketId, orderId, minAdmissionSequence = 0, limit = 50, after = null)
        assertEquals(OrderQueryCode.QUERY_NOT_READY, fills.code)
        assertTrue(fills.fills.isEmpty())
    }

    @Test
    fun `실제 매칭 원문으로 양쪽 주문과 취소 반환을 저장하고 재개방 중복에도 최초 결과를 보존한다`() {
        val f = fixture()
        val maker = f.input(1, side = Side.SELL)
        val taker = f.input(2, quantity = 1)
        f.verify(2, 3)
        assertEquals(1L, f.admit(maker))
        assertNull(f.read(maker).record!!.remainingQuantity)
        assertEquals(2L, f.match(f.owner.apply(maker).result!!))
        assertEquals(3L, f.admit(taker))
        val partial = f.owner.apply(taker).result!!
        assertEquals(4L, f.match(partial))
        assertEquals(1L, f.read(maker).record!!.filledQuantity)
        assertEquals(2L, f.read(maker).record!!.remainingQuantity)
        assertEquals(OrderQueryOrderState.FILLED, f.read(taker).record!!.state)
        val cancelled = f.owner.apply(f.cancel(maker, 3)).result!!
        assertEquals(5L, f.match(cancelled))
        val before = f.read(maker).record!!
        assertEquals(OrderQueryOrderState.CANCELLED, before.state)
        assertEquals(1L, before.filledQuantity)
        assertEquals(0L, before.remainingQuantity)
        assertEquals(2L, before.cancelledQuantity)
        assertEquals(OrderQueryFinancialStatus.PENDING, before.financialStatus)
        assertEquals(6L, f.feed.applyFinancial(f.watermark(3)))
        assertEquals(
            1L,
            f.feed
                .progress()
                .financialThrough
                .getValue(f.a.market.marketId.value),
        )
        assertEquals(7L, f.feed.applyFinancial(f.watermark(3)))
        assertEquals(8L, f.feed.applyFinancial(f.watermark(3)))
        f.verify(2, 3)
        val saved = f.read(maker)
        assertEquals(OrderQueryLifecycle.READY, saved.progress!!.lifecycle)
        assertEquals(OrderQueryFreshness.CAUGHT_UP, saved.progress!!.freshness)
        assertEquals(OrderQueryFinancialStatus.APPLIED, saved.record!!.financialStatus)
        val reopened = f.reopen()
        assertEquals(saved, reopened.read(maker))
        assertEquals(1L, reopened.admit(maker))
        assertEquals(4L, reopened.match(partial))
        assertEquals(5L, reopened.match(cancelled))
        assertEquals(saved, reopened.read(maker))
        assertEquals(
            3L,
            reopened.feed
                .progress()
                .matchingThrough
                .getValue(f.a.market.marketId.value),
        )
        assertContentEquals(f.resultBytes(partial), f.raw("MATCHING", f.a.market.marketId.value, 2))
        assertContentEquals(f.admissionBytes(maker), f.raw("ADMISSION", "funds", 1))
    }

    @Test
    fun `Archive 페이지를 잠근 시점에 어느 한 원본이라도 후퇴하면 해당 페이지 전체를 보류한다`() {
        val source = "a".repeat(64)
        val f = fixture(sourceIdentity = source, settlementEnabled = true)
        val first = f.input(1, side = Side.SELL)
        val market = first.order.marketId.value
        val result = assertNotNull(f.owner.apply(first).result)
        val admission = listOf(first to f.admissionBytes(first))
        val matching = listOf(result to f.resultBytes(result))
        val settlement = listOf(f.settlement(result))
        val ledger = listOf(f.ledgerBatch(1))

        fun saved() = ArchiveWritePosition(source, f.feed.progress(), f.feed.ledgerThrough())

        val empty = saved()
        assertFailsWith<ArchivePositionRegressedException> {
            f.feed.applyAdmissionPage(admission, empty.copy(admissions = 1))
        }
        assertEquals(empty, saved())
        f.feed.applyAdmissionPage(admission, empty)
        val admitted = saved()
        assertFailsWith<ArchivePositionRegressedException> {
            f.feed.applyMatchingPage(matching, admitted.copy(matches = admitted.matches + (market to 1L)))
        }
        assertEquals(admitted, saved())
        f.feed.applyMatchingPage(matching, admitted)
        val matched = saved()
        assertFailsWith<ArchivePositionRegressedException> {
            f.feed.applySettlementPage(settlement, matched.copy(ledger = 1))
        }
        assertEquals(matched, saved())
        f.feed.applySettlementPage(settlement, matched)
        val settled = saved()
        assertFailsWith<ArchivePositionRegressedException> {
            f.feed.applyFinancialPage(1, f.watermark(1), settled.copy(settlements = settled.settlements + (market to 2L)))
        }
        assertEquals(settled, saved())
        f.feed.applyFinancialPage(1, f.watermark(1), settled)
        val applied = saved()
        assertFailsWith<ArchivePositionRegressedException> {
            f.feed.applyArchiveLedgerPage(ledger, applied.copy(financial = applied.financial + (market to 2L)))
        }
        assertEquals(applied, saved())
        assertEquals(1L, f.feed.applyArchiveLedgerPage(ledger, applied))
    }

    @Test
    fun `앞서간 수집기가 있으면 같은 페이지의 재전송은 허용하되 대사는 최신 위치에서 다시 한다`() {
        val source = "a".repeat(64)
        val f = fixture(sourceIdentity = source, settlementEnabled = true)
        val first = f.input(1, side = Side.SELL)
        val admission = listOf(first to f.admissionBytes(first))
        val before = f.feed.progress()
        val previous = ArchiveWritePosition(source, before, 0)
        val matching = f.streams.mapValues { bounds(0) }
        f.admit(first)
        val admitted = f.feed.progress()
        f.feed.applyAdmissionPage(admission, previous)
        assertEquals(admitted, f.feed.progress())
        assertFailsWith<OrderQueryUnavailableException> {
            f.feed.verifySources(bounds(1), matching, expectedBeforeRead = before, expected = previous)
        }
        assertEquals(admitted, f.feed.progress())
        val current = ArchiveWritePosition(source, admitted, 0)
        val verified = f.feed.verifySources(bounds(1), matching, expectedBeforeRead = admitted, expected = current)
        assertEquals(OrderQueryLifecycle.READY, verified.lifecycle)
        assertEquals(1L, f.receiptCount("ADMISSION", 1))
    }

    @Test
    fun `금융 완료 페이지의 마지막 위치 쓰기가 실패하면 앞 주문의 완료도 롤백한다`() {
        val f = fixture(settlementEnabled = true)
        val maker = f.input(1, side = Side.SELL, quantity = 2)
        val first = f.input(2, quantity = 1)
        val second = f.input(3, quantity = 1)
        val settlements =
            listOf(maker, first, second).map { input ->
                f.admit(input)
                val result = assertNotNull(f.owner.apply(input).result)
                f.match(result)
                f.settlement(result)
            }
        val market = first.order.marketId.value
        f.verify(3, 3)
        val watermark = f.watermark(3)
        assertFailsWith<OrderQueryUnavailableException> { f.feed.applyFinancialPage(1, watermark) }
        assertEquals(3L, f.feed.applySettlementPage(settlements))
        val before = f.feed.progress()
        val firstPending = f.read(first).record
        val secondPending = f.read(second).record
        assertEquals(OrderQueryFinancialStatus.PENDING, firstPending?.financialStatus)
        assertEquals(OrderQueryFinancialStatus.PENDING, secondPending?.financialStatus)

        jdbc.jdbcTemplate.execute(
            """
            create function order_query.reject_financial_page_cursor() returns trigger language plpgsql as '
            begin
                if old.financial_through <> 2 or not exists (
                    select 1 from order_query.order_record where namespace = new.namespace and market_id = new.market_id
                        and order_id = tg_argv[0] and cast(record_payload ->> ''financialThrough'' as bigint) = 2
                ) then
                    raise exception ''prior financial effects were not applied inside the page'' using errcode = ''23514'';
                end if;
                raise exception ''injected financial page cursor failure'';
            end';
            """.trimIndent(),
        )
        jdbc.jdbcTemplate.execute(
            """
            create trigger reject_financial_page_cursor after update of financial_through on order_query.feed_stream
            for each row when (new.namespace = '${f.parameters.getValue("namespace")}' and new.financial_through = 3)
            execute function order_query.reject_financial_page_cursor('${first.order.orderId.value}')
            """.trimIndent(),
        )
        try {
            assertFailsWith<OrderQueryUnavailableException> { f.feed.applyFinancialPage(1, watermark) }
        } finally {
            jdbc.jdbcTemplate.execute("drop trigger reject_financial_page_cursor on order_query.feed_stream")
            jdbc.jdbcTemplate.execute("drop function order_query.reject_financial_page_cursor()")
        }
        assertEquals(before, f.feed.progress())
        assertEquals(firstPending, f.read(first).record)
        assertEquals(secondPending, f.read(second).record)

        val reopened = f.reopen()
        reopened.verify(3, 3)
        val revision = before.appliedRevision + 3
        assertEquals(revision, reopened.feed.applyFinancialPage(1, watermark))
        assertEquals(
            3L,
            reopened.feed
                .progress()
                .financialThrough
                .getValue(market),
        )
        assertEquals(2L, reopened.read(first).record?.financialThrough)
        assertEquals(3L, reopened.read(second).record?.financialThrough)
        assertEquals(OrderQueryFinancialStatus.APPLIED, reopened.read(maker).record?.financialStatus)
        assertEquals(revision, reopened.feed.applyFinancialPage(1, watermark))
        assertEquals(revision, reopened.feed.progress().appliedRevision)
    }

    @Test
    fun `먼저 받은 정산 위치는 주문을 만들지 않고 늦은 매칭의 금융 상태를 되돌리지 않는다`() {
        val f = fixture()
        f.verify(1, 1)
        f.feed.applyFinancial(f.watermark(1))
        val input = f.input(1)
        assertNull(f.read(input).record)
        f.admit(input)
        assertEquals(OrderQueryOrderState.MATCHING_PENDING, f.read(input).record!!.state)
        f.match(f.owner.apply(input).result!!)
        val saved = f.read(input)
        assertEquals(OrderQueryFinancialStatus.APPLIED, saved.record!!.financialStatus)
        assertEquals(1L, saved.record!!.financialThrough)
        assertEquals(3L, saved.progress!!.appliedRevision)
        assertEquals(3L, f.feed.applyFinancial(f.watermark(0)))
        assertEquals(saved, f.read(input))
    }

    @Test
    fun `정산 cursor 뒤의 같은 결과 주문만 갱신하고 이미 완료된 과거 행은 다시 쓰지 않는다`() {
        val f = fixture()
        f.verify(2, 2)
        val maker = f.input(1, side = Side.SELL)
        val taker = f.input(2)
        f.admit(maker)
        f.match(f.owner.apply(maker).result!!)
        f.admit(taker)
        f.match(f.owner.apply(taker).result!!)
        f.feed.applyFinancial(f.watermark(2))
        assertEquals(
            1L,
            f.feed
                .progress()
                .financialThrough
                .getValue(f.a.market.marketId.value),
        )
        assertEquals(OrderQueryFinancialStatus.PENDING, f.read(maker).record!!.financialStatus)
        assertEquals(OrderQueryFinancialStatus.PENDING, f.read(taker).record!!.financialStatus)
        f.feed.applyFinancial(f.watermark(2))
        val makerApplied = f.read(maker).record
        val takerApplied = f.read(taker).record
        val makerUpdated = f.updatedAt(maker)
        val takerUpdated = f.updatedAt(taker)
        assertEquals(OrderQueryFinancialStatus.APPLIED, makerApplied!!.financialStatus)
        assertEquals(OrderQueryFinancialStatus.APPLIED, takerApplied!!.financialStatus)
        val later = f.input(3)
        f.admit(later)
        f.match(f.owner.apply(later).result!!)
        f.feed.applyFinancial(f.watermark(3))
        assertEquals(OrderQueryFinancialStatus.APPLIED, f.read(later).record!!.financialStatus)
        assertEquals(makerApplied, f.read(maker).record)
        assertEquals(takerApplied, f.read(taker).record)
        assertEquals(makerUpdated, f.updatedAt(maker))
        assertEquals(takerUpdated, f.updatedAt(taker))
        assertEquals(
            3L,
            f.feed
                .progress()
                .financialThrough
                .getValue(f.a.market.marketId.value),
        )
    }

    @Test
    fun `접수와 매칭을 따라잡아도 확인된 정산 backlog가 남으면 LAGGING을 유지한다`() {
        val f = fixture()
        f.verify(0, 0)
        val input = f.input(1)
        f.admit(input)
        f.match(f.owner.apply(input).result!!)
        val heads = f.streams.mapValues { if (it.key == f.a.market.marketId.value) 1L else 0L }
        f.feed.verifySources(bounds(1), f.streams.mapValues { bounds(heads.getValue(it.key)) }, heads)
        val lagging = f.read(input)
        assertEquals(OrderQueryLifecycle.READY, lagging.progress!!.lifecycle)
        assertEquals(OrderQueryFreshness.LAGGING, lagging.progress!!.freshness)
        assertEquals(3L, lagging.progress!!.observedRevision)
        f.feed.applyFinancial(f.watermark(1))
        f.feed.verifySources(bounds(1), f.streams.mapValues { bounds(heads.getValue(it.key)) }, heads)
        assertEquals(OrderQueryFreshness.CAUGHT_UP, f.read(input).progress!!.freshness)
    }

    @Test
    fun `매칭의 접수 원문이 없으면 전체 결과와 cursor를 저장하지 않고 같은 원문으로 재개한다`() {
        val f = fixture()
        f.verify(2, 2)
        val maker = f.input(1, side = Side.SELL)
        val taker = f.input(2, quantity = 1)
        f.admit(maker)
        f.match(f.owner.apply(maker).result!!)
        val partial = f.owner.apply(taker).result!!
        val previous = f.feed.progress()
        val waiting = assertFailsWith<OrderQueryOriginsPendingException> { f.match(partial) }
        assertEquals(2L, waiting.admissionSequence)
        assertEquals(previous, f.feed.progress())
        assertEquals(3L, f.read(maker).record!!.remainingQuantity)
        assertEquals(0L, f.receiptCount("MATCHING", 2))
        f.admit(taker)
        f.match(partial)
        assertEquals(2L, f.read(maker).record!!.remainingQuantity)
        assertEquals(1L, f.read(taker).record!!.filledQuantity)
    }

    @Test
    fun `중간 SQL 실패는 maker taker 원문 revision cursor를 모두 롤백하고 재시도로 한 번만 반영한다`() {
        val f = fixture()
        f.verify(2, 2)
        val maker = f.input(1, side = Side.SELL)
        val taker = f.input(2, quantity = 1)
        f.admit(maker)
        f.admit(taker)
        f.match(f.owner.apply(maker).result!!)
        val partial = f.owner.apply(taker).result!!
        val previousMaker = f.read(maker)
        val previousTaker = f.read(taker)
        val previous = f.feed.progress()
        // 주문 행 저장 뒤 실제 PostgreSQL 오류가 나면 원본 트랜잭션 전체가 롤백돼야 한다.
        jdbc.jdbcTemplate.execute(
            """
            create function order_query.reject_feed_receipt() returns trigger language plpgsql as '
            begin raise exception ''injected source receipt failure''; end';
            """.trimIndent(),
        )
        jdbc.jdbcTemplate.execute(
            "create trigger reject_feed_receipt before insert on order_query.source_receipt " +
                "for each row execute function order_query.reject_feed_receipt()",
        )
        try {
            assertFailsWith<OrderQueryUnavailableException> { f.match(partial) }
        } finally {
            jdbc.jdbcTemplate.execute("drop trigger reject_feed_receipt on order_query.source_receipt")
            jdbc.jdbcTemplate.execute("drop function order_query.reject_feed_receipt()")
        }
        assertEquals(previous, f.feed.progress())
        assertEquals(previousMaker, f.read(maker))
        assertEquals(previousTaker, f.read(taker))
        assertEquals(0L, f.receiptCount("MATCHING", 2))
        assertEquals(previous.appliedRevision + 1, f.match(partial))
        assertEquals(2L, f.read(maker).record!!.remainingQuantity)
        assertEquals(1L, f.read(taker).record!!.filledQuantity)
    }

    @Test
    fun `매칭 페이지의 두 번째 영수증이 실패하면 앞 결과도 롤백하고 재시도에서 한 번씩 저장한다`() {
        val f = fixture()
        val maker = f.input(1, side = Side.SELL)
        val taker = f.input(2, quantity = 1)
        val admissions = listOf(maker to f.admissionBytes(maker), taker to f.admissionBytes(taker))
        f.feed.applyAdmissionPage(admissions)
        f.feed.applyAdmissionPage(admissions)
        assertEquals(1L, f.receiptCount("ADMISSION", 1))
        assertEquals(1L, f.receiptCount("ADMISSION", 2))
        val resting = f.owner.apply(maker).result!!
        val matched = f.owner.apply(taker).result!!
        val results = listOf(resting to f.resultBytes(resting), matched to f.resultBytes(matched))
        val previous = f.feed.progress()
        val previousMaker = f.read(maker)
        val previousTaker = f.read(taker)
        jdbc.jdbcTemplate.execute(
            """
            create function order_query.reject_second_matching_receipt() returns trigger language plpgsql as '
            begin raise exception ''injected matching page receipt failure''; end';
            """.trimIndent(),
        )
        jdbc.jdbcTemplate.execute(
            """
            create trigger reject_second_matching_receipt before insert on order_query.source_receipt
            for each row when (new.source_kind = 'MATCHING' and new.source_sequence = 2)
            execute function order_query.reject_second_matching_receipt()
            """.trimIndent(),
        )
        try {
            assertFailsWith<OrderQueryUnavailableException> { f.feed.applyMatchingPage(results) }
        } finally {
            jdbc.jdbcTemplate.execute("drop trigger reject_second_matching_receipt on order_query.source_receipt")
            jdbc.jdbcTemplate.execute("drop function order_query.reject_second_matching_receipt()")
        }
        assertEquals(previous, f.feed.progress())
        assertEquals(previousMaker, f.read(maker))
        assertEquals(previousTaker, f.read(taker))
        assertEquals(0L, f.receiptCount("MATCHING", 1))
        assertEquals(0L, f.receiptCount("MATCHING", 2))

        val reopened = f.reopen()
        reopened.feed.applyMatchingPage(results)
        val applied = reopened.feed.progress()
        reopened.feed.applyMatchingPage(results)
        assertEquals(applied, reopened.feed.progress())
        assertEquals(previous.appliedRevision + 2, applied.appliedRevision)
        assertEquals(2L, applied.matchingThrough.getValue(resting.stream.marketId.value))
        assertEquals(1L, reopened.receiptCount("MATCHING", 1))
        assertEquals(1L, reopened.receiptCount("MATCHING", 2))
        assertEquals(1L, reopened.read(taker).record!!.filledQuantity)
    }

    @Test
    fun `두 번째 체결의 분개 저장 실패는 두 체결과 저장 위치를 함께 롤백한다`() {
        val f = fixture(settlementEnabled = true)
        val firstMaker = f.owner.apply(f.input(1, side = Side.SELL, quantity = 1)).result!!
        val secondMaker = f.owner.apply(f.input(2, side = Side.SELL, quantity = 1)).result!!
        val result = f.owner.apply(f.input(3, quantity = 2)).result!!
        val market = result.stream.marketId.value

        f.feed.applySettlement(SettlementFact(firstMaker.stream, firstMaker.resultSequence, emptyList()))
        f.feed.applySettlement(SettlementFact(secondMaker.stream, secondMaker.resultSequence, emptyList()))
        val progressBeforeWrite = f.feed.progress()
        assertEquals(2L, progressBeforeWrite.settlementThrough.getValue(market))
        assertEquals(0L, f.settlementTransactionCount())

        val settled = f.settlement(result)
        assertEquals(2, settled.fills.size)
        val secondFill = settled.fills.last()
        val secondSettlementId = secondFill.transaction.ledgerTransactionId
        jdbc.jdbcTemplate.execute(
            """
            create function order_query.reject_settlement_posting() returns trigger language plpgsql as '
            begin raise exception ''injected settlement posting failure''; end';
            """.trimIndent(),
        )
        jdbc.jdbcTemplate.execute(
            """
            create trigger reject_settlement_posting before insert on order_query.settlement_posting
            for each row when (new.settlement_id = '$secondSettlementId' and new.posting_sequence = 2)
            execute function order_query.reject_settlement_posting()
            """.trimIndent(),
        )
        try {
            assertFailsWith<OrderQueryUnavailableException> { f.feed.applySettlement(settled) }
        } finally {
            jdbc.jdbcTemplate.execute("drop trigger reject_settlement_posting on order_query.settlement_posting")
            jdbc.jdbcTemplate.execute("drop function order_query.reject_settlement_posting()")
        }
        val progressAfterFailure = f.feed.progress()
        assertEquals(2L, progressAfterFailure.settlementThrough.getValue(market))
        assertEquals(0L, f.settlementTransactionCount())
        assertEquals(0L, f.settlementPostingCount())

        assertEquals(3L, f.feed.applySettlement(settled))
        val reopened = f.reopen()
        val progressAfterRetry = reopened.feed.progress()
        assertEquals(3L, progressAfterRetry.settlementThrough.getValue(market))
        assertEquals(2L, f.settlementTransactionCount())
        assertEquals(8L, f.settlementPostingCount())
        assertEquals(0L, progressAfterRetry.financialThrough.getValue(market))
    }

    @Test
    fun `정산 페이지의 두 번째 결과 쓰기가 실패하면 앞 결과와 저장 위치도 롤백한다`() {
        val f = fixture(settlementEnabled = true)
        val maker = f.owner.apply(f.input(1, side = Side.SELL, quantity = 2)).result!!
        val firstMatch = f.owner.apply(f.input(2, quantity = 1)).result!!
        val secondMatch = f.owner.apply(f.input(3, quantity = 1)).result!!
        val market = firstMatch.stream.marketId.value
        val page = listOf(f.settlement(maker), f.settlement(firstMatch), f.settlement(secondMatch))
        val secondSettlementId =
            page
                .last()
                .fills
                .single()
                .transaction.ledgerTransactionId

        jdbc.jdbcTemplate.execute(
            """
            create function order_query.reject_settlement_page_posting() returns trigger language plpgsql as '
            begin raise exception ''injected settlement page posting failure''; end';
            """.trimIndent(),
        )
        jdbc.jdbcTemplate.execute(
            """
            create trigger reject_settlement_page_posting before insert on order_query.settlement_posting
            for each row when (new.settlement_id = '$secondSettlementId' and new.posting_sequence = 2)
            execute function order_query.reject_settlement_page_posting()
            """.trimIndent(),
        )
        try {
            assertFailsWith<OrderQueryUnavailableException> { f.feed.applySettlementPage(page) }
        } finally {
            jdbc.jdbcTemplate.execute("drop trigger reject_settlement_page_posting on order_query.settlement_posting")
            jdbc.jdbcTemplate.execute("drop function order_query.reject_settlement_page_posting()")
        }
        assertEquals(
            0L,
            f.feed
                .progress()
                .settlementThrough
                .getValue(market),
        )
        assertEquals(0L, f.settlementTransactionCount())
        assertEquals(0L, f.settlementPostingCount())

        val reopened = f.reopen()
        assertEquals(1L, reopened.feed.applySettlement(page.first()))
        assertEquals(3L, reopened.feed.applySettlementPage(page))
        assertEquals(3L, reopened.feed.applySettlementPage(page))
        assertEquals(2L, reopened.settlementTransactionCount())
        assertEquals(8L, reopened.settlementPostingCount())
        val progress = reopened.feed.progress()
        assertEquals(3L, progress.settlementThrough.getValue(market))
        assertEquals(0L, progress.financialThrough.getValue(market))
    }

    @Test
    fun `새 정산 결과의 두 번째 체결 ID가 충돌하면 첫 체결과 저장 위치도 롤백한다`() {
        val f = fixture(settlementEnabled = true)
        val firstMaker = f.owner.apply(f.input(1, side = Side.SELL, quantity = 1)).result!!
        val secondMaker = f.owner.apply(f.input(2, side = Side.SELL, quantity = 1)).result!!
        val result = f.owner.apply(f.input(3, quantity = 2)).result!!
        f.feed.applySettlement(SettlementFact(firstMaker.stream, firstMaker.resultSequence, emptyList()))
        f.feed.applySettlement(SettlementFact(secondMaker.stream, secondMaker.resultSequence, emptyList()))

        val settled = f.settlement(result)
        assertEquals(2, settled.fills.size)
        val storedFill = settled.fills.last()
        f.feed.applySettlement(SettlementFact(result.stream, result.resultSequence, listOf(storedFill)))

        val conflicting = SettlementFact(result.stream, result.resultSequence + 1, settled.fills)
        assertFailsWith<OrderQueryWriteConflictException> { f.feed.applySettlement(conflicting) }
        val progress = f.reopen().feed.progress()
        assertEquals(OrderQueryLifecycle.BLOCKED, progress.lifecycle)
        assertEquals(result.resultSequence, progress.settlementThrough.getValue(result.stream.marketId.value))
        assertEquals(1L, f.settlementTransactionCount())
        assertEquals(4L, f.settlementPostingCount())
    }

    @Test
    fun `같은 정산 원문의 동시 재시도는 한 건을 남기고 최초 시각이 바뀌면 차단한다`() {
        val f = fixture(settlementEnabled = true)
        val maker = f.owner.apply(f.input(1, side = Side.SELL, quantity = 1)).result!!
        val result = f.owner.apply(f.input(2, quantity = 1)).result!!
        f.feed.applySettlement(SettlementFact(maker.stream, maker.resultSequence, emptyList()))
        val settled = f.settlement(result)
        val sameSequence =
            Executors.newFixedThreadPool(2).use { pool ->
                List(2) { pool.submit(Callable { f.reopen().feed.applySettlement(settled) }) }.map { it.get() }
            }
        assertEquals(listOf(2L, 2L), sameSequence)
        assertEquals(1L, f.settlementTransactionCount())
        assertEquals(4L, f.settlementPostingCount())

        val fill = settled.fills.single()
        val conflicting = f.settlement(result, occurredAt = fill.transaction.occurredAt.plusMillis(1))
        assertFailsWith<OrderQueryWriteConflictException> { f.reopen().feed.applySettlement(conflicting) }
        val blockedProgress = f.feed.progress()
        val market = result.stream.marketId.value
        assertEquals(OrderQueryLifecycle.BLOCKED, blockedProgress.lifecycle)
        assertEquals(2L, blockedProgress.settlementThrough.getValue(market))
        assertEquals(1L, f.settlementTransactionCount())
        assertEquals(4L, f.settlementPostingCount())
    }

    @Test
    fun `동일 원문 동시 재시도는 최초 revision 하나를 공유하고 다른 원문은 지속적으로 차단한다`() {
        val f = fixture()
        f.verify(1, 0)
        val input = f.input(1)
        val revisions =
            Executors.newFixedThreadPool(2).use { pool ->
                List(2) { pool.submit(Callable { f.reopen().admit(input) }) }.map { it.get() }
            }
        assertEquals(listOf(1L, 1L), revisions)
        val saved = f.read(input).record
        assertEquals(1L, f.receiptCount("ADMISSION", 1))
        assertFailsWith<OrderQueryWriteConflictException> {
            f.feed.applyAdmission(input, f.admissionBytes(input) + byteArrayOf(1))
        }
        assertEquals(OrderQueryLifecycle.BLOCKED, f.feed.progress().lifecycle)
        assertEquals(saved, f.read(input).record)
        assertEquals(1L, f.reopen().admit(input))
        assertEquals(
            OrderQueryLifecycle.BLOCKED,
            f
                .reopen()
                .feed
                .progress()
                .lifecycle,
        )
    }

    @Test
    fun `새 DB에서 genesis 없는 원본과 이미 회수된 공백은 준비 완료로 바꾸지 않는다`() {
        val absent = fixture()
        assertFailsWith<OrderQueryWriteConflictException> {
            absent.feed.verifySources(bounds(0, genesis = false), absent.streams.mapValues { bounds(0, genesis = false) })
        }
        assertEquals(OrderQueryLifecycle.BLOCKED, absent.feed.progress().lifecycle)
        val pruned = fixture()
        assertFailsWith<OrderQueryWriteConflictException> {
            pruned.feed.verifySources(bounds(2, retired = 1), pruned.streams.mapValues { bounds(0) })
        }
        assertEquals(OrderQueryLifecycle.BLOCKED, pruned.feed.progress().lifecycle)
        val proven = fixture()
        proven.verify(0, 0)
        assertEquals(OrderQueryLifecycle.READY, proven.feed.progress().lifecycle)
        proven.feed.suspendProjection()
        proven.verify(0, 0)
        assertEquals(OrderQueryLifecycle.READY, proven.feed.progress().lifecycle)
    }

    @Test
    fun `지원 밖 마켓도 원본 manifest에서 분류해 전역 접수 prefix를 연속 저장한다`() {
        val f = fixture(supportedOnlyA = true)
        f.verify(3, 0)
        f.admit(f.input(1))
        val unsupported = f.input(2, market = f.b, marketAdmission = 1)
        f.admit(unsupported)
        f.admit(f.input(3, dispatch = 2, marketAdmission = 2))
        assertEquals(3L, f.feed.progress().admissionThrough)
        assertEquals(3L, f.read(f.input(1)).progress!!.coveredAdmissionSequence)
        assertNull(f.query.read(f.b.market.marketId.value, unsupported.order.orderId.value).record)
        assertEquals(
            "UNSUPPORTED_QUERY_MARKET",
            jdbc.queryForObject(
                """
                select classification from order_query.source_receipt
                where namespace = :namespace and source_kind = 'ADMISSION' and source_sequence = 2
                """.trimIndent(),
                f.parameters,
                String::class.java,
            ),
        )
    }

    @Test
    fun `source 관찰 중 다른 WAS의 cursor 전진은 허용하고 관찰 전 cursor보다 뒤인 head만 차단한다`() {
        for (regressed in listOf("admission", "matching", "financial")) {
            val f = fixture()
            val beforeRead = f.feed.progress()
            val writer = f.reopen()
            val input = f.input(1)
            writer.admit(input)
            writer.match(f.owner.apply(input).result!!)
            writer.feed.applyFinancial(f.watermark(1))
            val staleMatching = f.streams.mapValues { bounds(0) }
            val staleFinancial = f.streams.mapValues { 0L }
            val verified = f.feed.verifySources(bounds(0), staleMatching, staleFinancial, beforeRead)
            assertEquals(OrderQueryLifecycle.READY, verified.lifecycle)
            assertEquals(1L, verified.admissionThrough)
            assertEquals(1L, verified.matchingThrough.getValue(f.a.market.marketId.value))
            assertEquals(1L, verified.financialThrough.getValue(f.a.market.marketId.value))
            val current = f.feed.progress()
            val matching =
                f.streams.mapValues { (market, _) ->
                    bounds(if (market == f.a.market.marketId.value && regressed != "matching") 1 else 0)
                }
            val financial =
                f.streams.mapValues { (market, _) ->
                    if (market == f.a.market.marketId.value && regressed != "financial") 1L else 0L
                }
            assertFailsWith<OrderQueryWriteConflictException>(regressed) {
                f.feed.verifySources(bounds(if (regressed == "admission") 0 else 1), matching, financial, current)
            }
            assertEquals(OrderQueryLifecycle.BLOCKED, f.feed.progress().lifecycle)
            assertEquals(OrderQueryFinancialStatus.APPLIED, f.read(input).record!!.financialStatus)
        }
    }

    @Test
    fun `같은 consumer의 소스 lineage 정책 변경은 기존 cursor와 주문을 유지한 채 차단한다`() {
        val f = fixture()
        f.verify(1, 0)
        val input = f.input(1)
        f.admit(input)
        val saved = f.read(input).record
        assertFailsWith<OrderQueryWriteConflictException> {
            f.feed.initialize("query-was", f.streams.mapValues { it.value.copy(ownershipEpoch = 2) }, f.contexts)
        }
        assertEquals(OrderQueryLifecycle.BLOCKED, f.read(input).progress!!.lifecycle)
        assertEquals(saved, f.read(input).record)
        assertEquals(
            1L,
            f
                .reopen()
                .feed
                .progress()
                .admissionThrough,
        )
    }

    @Test
    fun `최대 길이 마켓도 접수 매칭 정산과 재개방 중복의 batch 식별자 상한을 넘지 않는다`() {
        for (length in listOf(239, 240, 256)) {
            val f = fixture(aMarketName = "A".repeat(length))
            val input = f.input(1)
            f.verify(1, 1)
            assertEquals(1L, f.admit(input))
            val result = f.owner.apply(input).result!!
            assertEquals(2L, f.match(result))
            assertEquals(3L, f.feed.applyFinancial(f.watermark(1)))
            f.verify(1, 1)
            val saved = f.read(input)
            assertEquals(OrderQueryLifecycle.READY, saved.progress!!.lifecycle)
            assertEquals(OrderQueryFinancialStatus.APPLIED, saved.record!!.financialStatus)
            val reopened = f.reopen()
            assertEquals(1L, reopened.admit(input))
            assertEquals(2L, reopened.match(result))
            assertEquals(3L, reopened.feed.applyFinancial(f.watermark(1)))
            assertEquals(saved, reopened.read(input))
            assertContentEquals(f.resultBytes(result), reopened.raw("MATCHING", f.a.market.marketId.value, 1))
        }
    }

    @Test
    fun `같은 원본 지문으로 재개방하고 다른 배치표 지문은 영구 차단한다`() {
        val f = fixture(sourceIdentity = "a".repeat(64))
        f.verify(1, 0)
        val storedPolicyFields =
            jdbc.queryForObject(
                """
                select count(*) from order_query.feed_consumer c,
                    jsonb_each(c.configuration_payload -> 'contexts') as entry(key, value)
                where c.namespace = :namespace and jsonb_exists(entry.value -> 'market', 'initialOrderRules')
                """.trimIndent(),
                f.parameters,
                Long::class.java,
            )
        assertEquals(0L, storedPolicyFields)
        val input = f.input(1)
        f.admit(input)
        val before = f.read(input)
        assertEquals(before, f.reopen().read(input))
        assertFailsWith<OrderQueryWriteConflictException> {
            f.feed.initialize("query-was", f.streams, f.contexts, "b".repeat(64))
        }
        assertEquals(OrderQueryLifecycle.BLOCKED, f.feed.progress().lifecycle)
        assertEquals(before.record, f.read(input).record)
        assertEquals(1L, f.feed.progress().admissionThrough)
    }

    @Test
    fun `준비 상태 저장이 실패해도 같은 WAS 조회는 원본 재검증 전까지 503을 유지한다`() {
        val f = fixture()
        f.verify(0, 0)
        assertEquals(
            OrderQueryLifecycle.READY,
            f.query
                .read(f.a.market.marketId.value, "absent")
                .progress!!
                .lifecycle,
        )
        rejectLifecycleWrites {
            assertFailsWith<OrderQueryUnavailableException> { f.feed.suspendProjection() }
            assertEquals("READY", durableLifecycle(f))
            assertEquals(
                OrderQueryLifecycle.INITIALIZING,
                f.query
                    .read(f.a.market.marketId.value, "absent")
                    .progress!!
                    .lifecycle,
            )
            val result =
                OrderQueryUseCaseImpl(f.query).get(
                    f.a.market.marketId.value,
                    f
                        .input(1)
                        .order.orderId.value,
                )
            assertEquals(OrderQueryCode.QUERY_NOT_READY, result.code)
        }
        f.verify(0, 0)
        assertEquals(
            OrderQueryLifecycle.READY,
            f.query
                .read(f.a.market.marketId.value, "absent")
                .progress!!
                .lifecycle,
        )
    }

    @Test
    fun `영구 차단 저장이 실패해도 조회는 닫히고 같은 이유의 재시도로 DB 차단을 남긴다`() {
        val f = fixture()
        f.verify(0, 0)
        rejectLifecycleWrites {
            assertFailsWith<OrderQueryUnavailableException> { f.feed.block("source identity differs") }
            assertEquals("READY", durableLifecycle(f))
            assertEquals(
                OrderQueryLifecycle.BLOCKED,
                f.query
                    .read(f.a.market.marketId.value, "absent")
                    .progress!!
                    .lifecycle,
            )
            val result =
                OrderQueryUseCaseImpl(f.query).get(
                    f.a.market.marketId.value,
                    f
                        .input(1)
                        .order.orderId.value,
                )
            assertEquals(OrderQueryCode.QUERY_NOT_READY, result.code)
        }
        f.feed.block("source identity differs")
        assertEquals("BLOCKED", durableLifecycle(f))
        assertEquals(
            OrderQueryLifecycle.BLOCKED,
            f
                .reopen()
                .query
                .read(f.a.market.marketId.value, "absent")
                .progress!!
                .lifecycle,
        )
        assertEquals(0L, f.feed.progress().admissionThrough)
    }

    @Test
    fun `조회 원본과 활성 마켓이 여전히 같을 때만 Redis 목록을 다시 공개할 수 있다`() {
        val previousSource = "a".repeat(64)
        val currentSource = "b".repeat(64)
        val f = fixture(sourceIdentity = previousSource, settlementEnabled = true)
        val markets = f.namespace.markets
        val scales = mapOf("USDT" to 6)
        var publications = 0
        f.feed.publishCatalogIfCurrent(previousSource, markets, scales) { publications++ }
        assertEquals(0, publications)

        f.verify(0, 0)
        f.feed.publishCatalogIfCurrent(previousSource, markets, scales) { publications++ }
        assertEquals(1, publications)

        assertEquals(
            1,
            jdbc.update(
                """
                update order_query.feed_consumer
                set configuration_payload = jsonb_set(configuration_payload, '{sourceIdentity}', to_jsonb(cast(:source as text)))
                where namespace = :namespace
                """.trimIndent(),
                f.parameters + ("source" to currentSource),
            ),
        )
        f.feed.publishCatalogIfCurrent(previousSource, markets, scales) { publications++ }
        f.feed.publishCatalogIfCurrent(currentSource, markets - f.a.market.marketId.value, scales) { publications++ }
        assertEquals(1, publications)
        f.feed.publishCatalogIfCurrent(currentSource, markets, scales) { publications++ }
        assertEquals(2, publications)
    }

    @Test
    fun `최초 공개 응답이 실패해도 기존 자릿수는 DB에 남아 다음 배치의 변경을 거절한다`() {
        val source = "a".repeat(64)
        val f = fixture(sourceIdentity = source, settlementEnabled = true)
        val priorSources = setOf(source)
        val previousAssets = setOf("USDT")
        val scales = mapOf("USDT" to 6)
        f.verify(0, 0)
        assertFailsWith<OrderQueryInconsistentException> {
            f.feed.verifyActivationAssetScales(priorSources, previousAssets, scales)
        }

        assertFailsWith<IllegalStateException> {
            f.feed.publishCatalogIfCurrent(source, f.namespace.markets, scales) { error("Redis 공개 결과 유실") }
        }
        val reopened = f.reopen().feed
        reopened.verifyActivationAssetScales(priorSources, previousAssets, scales + ("KRW" to 0))
        assertFailsWith<OrderQueryInconsistentException> {
            reopened.verifyActivationAssetScales(priorSources, previousAssets, mapOf("USDT" to 8))
        }
        assertFailsWith<OrderQueryInconsistentException> {
            reopened.publishCatalogIfCurrent(source, f.namespace.markets, mapOf("USDT" to 8)) {
                error("기존 자릿수를 소급 변경할 수 없습니다")
            }
        }
    }

    @Test
    fun `자릿수가 틀린 배치를 거절한 뒤 원래 조회를 유지하고 수정 배치를 적용한다`() {
        val configured = fixture()
        val funds = ClusterLineage(identities.incrementAndGet(), 42)
        val oldMarket = configured.a.market.marketId.value
        val oldMarkets = setOf(oldMarket)
        val newMarket = configured.b.market.marketId.value
        val allMarkets = setOf(oldMarket, newMarket)
        val streams = configured.streams.mapValues { (_, stream) -> stream.copy(fundsLineage = funds) }
        val oldSource = "a".repeat(64)
        val rejectedSource = "b".repeat(64)
        val correctedSource = "c".repeat(64)
        val oldScales = mapOf("QUOTE" to 6)
        val previousAssets = setOf("QUOTE")

        fun store(markets: Set<String>): PostgresOrderQueryFeedStore {
            val namespace = OrderQueryNamespace(funds, markets)
            val queryStore = PostgresOrderQueryStore(namespace, jdbc, DataSourceTransactionManager(jdbc.jdbcTemplate.dataSource!!))
            return PostgresOrderQueryFeedStore(queryStore, jdbc)
        }

        val old = store(oldMarkets)
        old.initialize("query-was", streams.filterKeys { it == oldMarket }, mapOf(oldMarket to configured.a), oldSource, true)
        old.verifySources(bounds(0), mapOf(oldMarket to bounds(0)))
        old.publishCatalogIfCurrent(oldSource, oldMarkets, oldScales) {}
        assertFailsWith<OrderQueryInconsistentException> {
            store(allMarkets).initialize(
                "query-was",
                streams,
                configured.contexts,
                rejectedSource,
                true,
                OrderQueryMarketActivation(setOf(oldSource), previousAssets, mapOf("QUOTE" to 8)),
            )
        }
        assertEquals(OrderQueryLifecycle.READY, old.progress().lifecycle)
        assertEquals(oldMarkets, old.progress().matchingThrough.keys)

        val corrected = store(allMarkets)
        corrected.initialize(
            "query-was",
            streams,
            configured.contexts,
            correctedSource,
            true,
            OrderQueryMarketActivation(setOf(oldSource), previousAssets, oldScales),
        )
        assertEquals(mapOf(oldMarket to 0L, newMarket to 0L), corrected.progress().matchingThrough)
        corrected.verifyActivationAssetScales(setOf(correctedSource), previousAssets, oldScales)
    }

    @Test
    fun `원장 페이지 안과 저장 경계에서 같은 지급 로그 위치나 이전 위치를 거절한다`() {
        val f = fixture()
        val first = f.ledgerBatch(1)
        val second = f.ledgerBatch(2)
        assertEquals(1L, f.feed.applyLedgerPage(listOf(first)))

        for (position in listOf(first.logPosition, first.logPosition - 1)) {
            val failure = assertFailsWith<OrderQueryLedgerException> { f.feed.applyLedgerPage(listOf(f.ledgerBatch(2, position))) }
            assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, failure.reason)
        }
        for (position in listOf(second.logPosition, second.logPosition - 1)) {
            val failure =
                assertFailsWith<OrderQueryLedgerException> { f.feed.applyLedgerPage(listOf(second, f.ledgerBatch(3, position))) }
            assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, failure.reason)
        }
        assertEquals(1L, f.feed.ledgerThrough())
        f.feed.verifyLedgerPrefix(1)
    }

    @Test
    fun `원장 재전송은 같은 원문만 허용하고 공백이나 원문 차이 뒤의 묶음을 저장하지 않는다`() {
        val f = fixture()
        val second = f.ledgerBatch(2)
        val third = f.ledgerBatch(3)
        val fourth = f.ledgerBatch(4)
        val committed = listOf(f.ledgerBatch(1), second)
        assertEquals(2L, f.feed.applyLedgerPage(committed))

        val reopened = f.reopen().feed
        assertEquals(2L, reopened.applyLedgerPage(committed))
        for (page in listOf(listOf(second, fourth), listOf(fourth))) {
            val gap = assertFailsWith<OrderQueryLedgerException> { reopened.applyLedgerPage(page) }
            assertEquals(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, gap.reason)
        }
        val changed = f.ledgerBatch(2, amount = 201)
        val conflict = assertFailsWith<OrderQueryLedgerException> { reopened.applyLedgerPage(listOf(changed, third)) }
        assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, conflict.reason)
        assertEquals(2L, f.feed.ledgerThrough())
        f.feed.verifyLedgerPrefix(2)

        assertEquals(3L, reopened.applyLedgerPage(listOf(second, third)))
        assertEquals(3L, f.feed.ledgerThrough())
        f.feed.verifyLedgerPrefix(3)
    }

    @Test
    fun `같은 접수 로그 위치의 두 예약을 저장하고 재전송해도 잔고에 한 번씩만 반영한다`() {
        val f = fixture(supportedOnlyA = true)
        val firstUser = UserId("u1")
        val secondUser = UserId("u2")
        val asset = f.a.market.quoteAssetId

        fun reserve(
            sequence: Long,
            position: Long,
            user: UserId,
            amount: Long,
        ) = FundsLedgerBatch(
            f.namespace.fundsLineage,
            sequence,
            position,
            listOf(balanceTransfer(user, asset, amount, LedgerTransactionType.RESERVE)),
        )

        val first = reserve(3L, 96L, firstUser, 300)
        val second = reserve(4L, 96L, secondUser, 200)
        assertEquals(3L, f.feed.applyLedgerPage(listOf(f.ledgerBatch(1, amount = 1_000), f.ledgerBatch(2, amount = 500), first)))

        val reopened = f.reopen()
        val projection = balanceProjection(reopened)
        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertEquals(4L, reopened.feed.applyLedgerPage(listOf(second)))
        assertEquals(4L, reopened.feed.applyLedgerPage(listOf(first, second)))
        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertFalse(projection.applyNextPage(listOf(f.a)))
        assertProjectedBalance(projection, firstUser.value, asset.value, 700, 300, through = 4)
        assertProjectedBalance(projection, secondUser.value, asset.value, 300, 200, through = 4)

        val changed = reserve(4L, 96L, secondUser, 201)
        val next = reserve(5L, 128L, firstUser, 20)
        val conflict = assertFailsWith<OrderQueryLedgerException> { reopened.feed.applyLedgerPage(listOf(changed, next)) }
        assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, conflict.reason)
        assertEquals(4L, reopened.feed.ledgerThrough())
        reopened.feed.verifyLedgerPrefix(4L)
    }

    @Test
    fun `기존 원장 마이그레이션 뒤 한 로그 위치에서 정산한 두 원장을 순번으로 저장한다`() {
        val f = migratedLedgerFixture
        assertEquals(1L, f.feed.applyLedgerPage(listOf(f.ledgerBatch(1))))
        f.owner.apply(f.input(1, side = Side.SELL, quantity = 2))
        val firstFill = f.settlement(f.owner.apply(f.input(2, quantity = 1)).result!!).fills.single()
        val secondFill = f.settlement(f.owner.apply(f.input(3, quantity = 1)).result!!).fills.single()
        val second = FundsLedgerBatch(f.namespace.fundsLineage, 2L, 64L, listOf(firstFill.transaction))
        val third = FundsLedgerBatch(f.namespace.fundsLineage, 3L, 64L, listOf(secondFill.transaction))
        assertEquals(2L, f.feed.applyLedgerPage(listOf(second)))
        assertEquals(3L, f.reopen().feed.applyLedgerPage(listOf(second, third)))
        assertEquals(3L, f.reopen().feed.applyLedgerPage(listOf(second, third)))
        f.feed.verifyLedgerPrefix(3L)

        val backwards = FundsLedgerBatch(f.namespace.fundsLineage, 4L, 63L, listOf(secondFill.transaction))
        val failure = assertFailsWith<OrderQueryLedgerException> { f.feed.applyLedgerPage(listOf(backwards)) }
        assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, failure.reason)
        assertEquals(3L, f.feed.ledgerThrough())
    }

    @Test
    fun `상위 DB 트랜잭션이 있으면 커밋 전 원장 확인 순번을 반환하지 않는다`() {
        val f = fixture()
        val transaction = TransactionTemplate(DataSourceTransactionManager(jdbc.jdbcTemplate.dataSource!!))
        val page = listOf(f.ledgerBatch(1))

        assertFailsWith<IllegalStateException> { transaction.executeWithoutResult { f.feed.applyLedgerPage(page) } }

        assertEquals(0L, f.feed.ledgerThrough())
        assertEquals(1L, f.feed.applyLedgerPage(page))
    }

    @Test
    fun `원장 페이지를 삽입한 뒤 Kafka 위치 쓰기에 실패하면 모든 신규 분개를 함께 롤백한다`() {
        val f = fixture(supportedOnlyA = true)
        val source = LedgerIngestionSource("broker-cluster", "funds-ledger", "topic-id", 0)
        val store = PostgresFundsLedgerIngestionStore(f.query, f.feed, jdbc)
        val first = store.append(expected = null, source = source, offset = 0, batch = f.ledgerBatch(1))
        val next = listOf(LedgerIngestionRecord(4, f.ledgerBatch(2)), LedgerIngestionRecord(7, f.ledgerBatch(3)))
        val observer = NamedParameterJdbcTemplate(dataSource())

        observer.jdbcTemplate.execute(
            """
            create function order_query.reject_test_kafka_position() returns trigger language plpgsql as ${'$'}${'$'}
            begin
                if new.namespace = tg_argv[0] then
                    if (select count(*) from order_query.funds_ledger_batch
                        where namespace = new.namespace and sequence between 2 and 3) <> 2 then
                        raise exception 'position write arrived before the ledger page';
                    end if;
                    raise exception 'position write rejected after ledger insert';
                end if;
                return new;
            end;
            ${'$'}${'$'};
            create trigger reject_test_kafka_position before update on order_query.kafka_funds_ledger_position
                for each row execute function order_query.reject_test_kafka_position('${f.query.database.namespaceKey}');
            """.trimIndent(),
        )
        try {
            val failure =
                assertFailsWith<LedgerIngestionStoreUnavailableException> {
                    store.appendPage(first, source, next)
                }
            assertTrue(assertNotNull(failure.cause?.message).contains("position write rejected after ledger insert"))
            assertEquals(listOf(1L), storedLedgerSequences(observer, f))
            assertEquals(listOf(1L to 1L), storedKafkaOffsets(observer, f))
        } finally {
            observer.jdbcTemplate.execute("drop trigger reject_test_kafka_position on order_query.kafka_funds_ledger_position")
            observer.jdbcTemplate.execute("drop function order_query.reject_test_kafka_position()")
        }

        val reopened = f.reopen()
        val restartedStore = PostgresFundsLedgerIngestionStore(reopened.query, reopened.feed, jdbc)
        val saved = restartedStore.readPosition()
        assertEquals(first, saved)
        assertEquals(LedgerIngestionPosition(source, nextOffset = 8, ledgerThrough = 3), restartedStore.appendPage(saved, source, next))
        assertEquals(listOf(1L, 2L, 3L), storedLedgerSequences(observer, f))
        assertEquals(listOf(8L to 3L), storedKafkaOffsets(observer, f))
    }

    @Test
    fun `Kafka 오프셋 공백과 동일 원장을 허용하며 충돌이나 낡은 위치는 저장하지 않는다`() {
        val f = fixture(supportedOnlyA = true)
        val source = LedgerIngestionSource("broker-cluster", "funds-ledger", "topic-id", 0)
        val store = PostgresFundsLedgerIngestionStore(f.query, f.feed, jdbc)
        val first = store.append(expected = null, source = source, offset = 2, batch = f.ledgerBatch(1))
        val second = store.append(first, source, offset = 5, batch = f.ledgerBatch(2))
        val afterDuplicate = store.append(second, source, offset = 8, batch = f.ledgerBatch(1))
        assertEquals(LedgerIngestionPosition(source, nextOffset = 9, ledgerThrough = 2), afterDuplicate)

        val conflicts = listOf(f.ledgerBatch(2, amount = 201), f.ledgerBatch(2, position = 65), f.ledgerBatch(4))
        for (conflict in conflicts) {
            assertFailsWith<OrderQueryLedgerException> { store.append(afterDuplicate, source, offset = 9, batch = conflict) }
        }
        assertFailsWith<LedgerIngestionPositionChangedException> { store.append(second, source, offset = 9, batch = f.ledgerBatch(3)) }
        assertFailsWith<IllegalArgumentException> { store.append(afterDuplicate, source, offset = 8, batch = f.ledgerBatch(3)) }
        assertEquals(afterDuplicate, store.readPosition())
        assertEquals(listOf(1L, 2L), storedLedgerSequences(jdbc, f))
        assertEquals(listOf(9L to 2L), storedKafkaOffsets(jdbc, f))
    }

    @Test
    fun `재전달 분개와 신규 분개를 묶어 저장하고 충돌이 생기면 페이지 전체를 유지한다`() {
        val f = fixture(supportedOnlyA = true)
        val source = LedgerIngestionSource("broker-cluster", "funds-ledger", "topic-id", 0)
        val store = PostgresFundsLedgerIngestionStore(f.query, f.feed, jdbc)
        val firstPage = listOf(LedgerIngestionRecord(2, f.ledgerBatch(1)), LedgerIngestionRecord(5, f.ledgerBatch(2)))
        val saved = store.appendPage(null, source, firstPage)

        val conflict = listOf(LedgerIngestionRecord(7, f.ledgerBatch(2, amount = 201)), LedgerIngestionRecord(9, f.ledgerBatch(3)))
        assertFailsWith<OrderQueryLedgerException> { store.appendPage(saved, source, conflict) }
        assertEquals(saved, store.readPosition())
        assertEquals(listOf(1L, 2L), storedLedgerSequences(jdbc, f))

        val replayAndNew = listOf(LedgerIngestionRecord(7, f.ledgerBatch(2)), LedgerIngestionRecord(9, f.ledgerBatch(3)))
        val expected = LedgerIngestionPosition(source, nextOffset = 10, ledgerThrough = 3)
        assertEquals(expected, store.appendPage(saved, source, replayAndNew))
        assertEquals(expected, store.readPosition())
        assertEquals(listOf(1L, 2L, 3L), storedLedgerSequences(jdbc, f))
    }

    @Test
    fun `원장에 대응하는 Kafka 위치가 없거나 원장 순번에 공백이 있으면 재개하지 않는다`() {
        val legacy = fixture(supportedOnlyA = true)
        legacy.feed.applyLedgerPage(listOf(legacy.ledgerBatch(1)))
        val legacyStore = PostgresFundsLedgerIngestionStore(legacy.query, legacy.feed, jdbc)
        assertFailsWith<IllegalStateException> { legacyStore.readPosition() }

        val f = fixture(supportedOnlyA = true)
        val source = LedgerIngestionSource("broker-cluster", "funds-ledger", "topic-id", 0)
        val store = PostgresFundsLedgerIngestionStore(f.query, f.feed, jdbc)
        assertNull(store.readPosition())
        val first = store.append(expected = null, source = source, offset = 0, batch = f.ledgerBatch(1))
        store.append(first, source, offset = 1, batch = f.ledgerBatch(2))
        jdbc.update("delete from order_query.funds_ledger_batch where namespace = :namespace and sequence = 1", f.parameters)
        assertFailsWith<OrderQueryLedgerException> { store.readPosition() }
    }

    @Test
    fun `전환 대조가 다르거나 오래됐거나 재개 위치 쓰기가 실패하면 기존 원장이 계속 저장된다`() {
        val f = fixture(supportedOnlyA = true)
        val source = LedgerIngestionSource("broker-cluster", "funds-ledger", "topic-id", 0)
        val store = PostgresFundsLedgerIngestionStore(f.query, f.feed, jdbc)
        val first = f.ledgerBatch(1)
        val second = f.ledgerBatch(2)
        val firstDigest = first.digestAfter(FundsLedgerBatch.GENESIS_DIGEST)
        val secondDigest = second.digestAfter(firstDigest)
        val throughSecond = LedgerIngestionPosition(source, nextOffset = 5, ledgerThrough = 2)
        f.feed.applyArchiveLedgerPage(listOf(first, second))
        assertNull(store.readCutoverPosition())

        val changedFirst = f.ledgerBatch(1, amount = 101).digestAfter(FundsLedgerBatch.GENESIS_DIGEST)
        val mismatch = assertFailsWith<OrderQueryLedgerException> { store.handoff(throughSecond, second.digestAfter(changedFirst)) }
        assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, mismatch.reason)
        assertEquals(emptyList(), storedKafkaOffsets(jdbc, f))

        val third = f.ledgerBatch(3)
        assertEquals(3L, f.feed.applyArchiveLedgerPage(listOf(third)))
        assertFailsWith<IllegalStateException> { store.handoff(throughSecond, secondDigest) }
        assertEquals(emptyList(), storedKafkaOffsets(jdbc, f))

        val observer = NamedParameterJdbcTemplate(dataSource())
        observer.jdbcTemplate.execute(
            """
            create function order_query.reject_test_kafka_handoff() returns trigger language plpgsql as $$
            begin
                if new.namespace = tg_argv[0] then
                    raise exception 'Kafka handoff rolled back after insert';
                end if;
                return new;
            end;
            $$;
            create trigger reject_test_kafka_handoff after insert on order_query.kafka_funds_ledger_position
                for each row execute function order_query.reject_test_kafka_handoff('${f.query.database.namespaceKey}');
            """.trimIndent(),
        )
        try {
            val throughThird = LedgerIngestionPosition(source, nextOffset = 7, ledgerThrough = 3)
            val failure =
                assertFailsWith<LedgerIngestionStoreUnavailableException> {
                    store.handoff(throughThird, third.digestAfter(secondDigest))
                }
            assertTrue(assertNotNull(failure.cause?.message).contains("Kafka handoff rolled back after insert"))
            assertEquals(emptyList(), storedKafkaOffsets(observer, f))
            assertEquals(listOf(1L, 2L, 3L), storedLedgerSequences(observer, f))
            assertEquals(4L, f.feed.applyArchiveLedgerPage(listOf(f.ledgerBatch(4))))
        } finally {
            observer.jdbcTemplate.execute("drop trigger reject_test_kafka_handoff on order_query.kafka_funds_ledger_position")
            observer.jdbcTemplate.execute("drop function order_query.reject_test_kafka_handoff()")
        }
    }

    @Test
    fun `전환 커밋 응답을 잃어도 재개 위치가 남고 Archive는 더 쓰지 않는다`() {
        val f = fixture(supportedOnlyA = true)
        val source = LedgerIngestionSource("broker-cluster", "funds-ledger", "topic-id", 0)
        val first = f.ledgerBatch(1)
        val second = f.ledgerBatch(2)
        val third = f.ledgerBatch(3)
        val digest = second.digestAfter(first.digestAfter(FundsLedgerBatch.GENESIS_DIGEST))
        val cut = LedgerIngestionPosition(source, nextOffset = 5, ledgerThrough = 2)
        f.feed.applyArchiveLedgerPage(listOf(first, second))

        val manager = DataSourceTransactionManager(jdbc.jdbcTemplate.dataSource!!)
        val connectionLostAfterCommit =
            object : PlatformTransactionManager by manager {
                override fun commit(status: TransactionStatus) {
                    manager.commit(status)
                    throw TransactionSystemException("전환 커밋 결과를 받기 전에 연결이 끊겼습니다")
                }
            }
        val interruptedQuery = PostgresOrderQueryStore(f.namespace, jdbc, connectionLostAfterCommit)
        val interruptedStore = PostgresFundsLedgerIngestionStore(interruptedQuery, f.feed, jdbc)
        val failure = assertFailsWith<LedgerIngestionStoreUnavailableException> { interruptedStore.handoff(cut, digest) }
        assertEquals("전환 커밋 결과를 받기 전에 연결이 끊겼습니다", failure.cause?.message)

        val reopened = f.reopen()
        val reopenedStore = PostgresFundsLedgerIngestionStore(reopened.query, reopened.feed, jdbc)
        assertEquals(cut, reopenedStore.readCutoverPosition())
        assertFailsWith<LedgerIngestionPositionChangedException> { reopenedStore.handoff(cut.copy(nextOffset = 6), digest) }
        assertFailsWith<OrderQueryWriteConflictException> { reopened.feed.applyLedgerPage(listOf(third)) }
        assertEquals(2L, reopened.feed.applyArchiveLedgerPage(listOf(second, third)))
        val gap = assertFailsWith<OrderQueryLedgerException> { reopened.feed.applyArchiveLedgerPage(listOf(f.ledgerBatch(4))) }
        assertEquals(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, gap.reason)
        assertEquals(listOf(1L, 2L), storedLedgerSequences(jdbc, f))
        assertEquals(listOf(5L to 2L), storedKafkaOffsets(jdbc, f))

        assertEquals(3L, reopenedStore.append(cut, source, offset = 9, batch = third).ledgerThrough)
        assertEquals(3L, reopened.feed.applyArchiveLedgerPage(listOf(second, third)))
        val changedThird = f.ledgerBatch(3, amount = 301)
        assertFailsWith<OrderQueryLedgerException> { reopened.feed.applyArchiveLedgerPage(listOf(changedThird)) }
        assertEquals(listOf(1L, 2L, 3L), storedLedgerSequences(jdbc, f))
        assertEquals(listOf(10L to 3L), storedKafkaOffsets(jdbc, f))
    }

    private fun storedLedgerSequences(
        observer: NamedParameterJdbcTemplate,
        f: Fixture,
    ): List<Long> =
        observer.query(
            "select sequence from order_query.funds_ledger_batch where namespace = :namespace order by sequence",
            f.parameters,
        ) { row, _ -> row.getLong("sequence") }

    private fun storedKafkaOffsets(
        observer: NamedParameterJdbcTemplate,
        f: Fixture,
    ): List<Pair<Long, Long>> =
        observer.query(
            "select next_offset, ledger_through from order_query.kafka_funds_ledger_position where namespace = :namespace",
            f.parameters,
        ) { row, _ -> row.getLong("next_offset") to row.getLong("ledger_through") }

    @Test
    fun `기존 원장에서 잔고를 채우고 같은 페이지를 다시 읽어도 지급은 한 번만 반영한다`() {
        val f = migratedBalanceFixture.reopen()
        val projection = balanceProjection(f)
        assertEquals(1L, projection.read("u1", "QUOTE").ledgerThrough)
        assertEquals(0L, projection.read("u1", "QUOTE").projectedThrough)

        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertProjectedBalance(projection, "u1", "QUOTE", 100, 0, through = 1)
        assertNull(projection.read("u1", "A").available)
        assertNull(projection.read("another-user", "QUOTE").available)

        val restarted = f.reopen()
        val reopenedProjection = balanceProjection(restarted)
        assertEquals(1L, restarted.feed.applyLedgerPage(listOf(f.ledgerBatch(1))))
        assertFalse(reopenedProjection.applyNextPage(listOf(f.a)))
        assertProjectedBalance(reopenedProjection, "u1", "QUOTE", 100, 0, through = 1)
    }

    @Test
    fun `잔고를 반영하고 읽는 트랜잭션은 호출자의 조회 스냅샷과 분리된다`() {
        val f = fixture(supportedOnlyA = true)
        f.feed.applyLedgerPage(listOf(f.ledgerBatch(1)))
        val transactionManager = DataSourceTransactionManager(requireNotNull(jdbc.jdbcTemplate.dataSource))
        val projection = balanceProjection(f, transactionManager)
        val outer =
            TransactionTemplate(transactionManager).apply {
                isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
                isReadOnly = true
            }
        val projectedThroughSql =
            """
            select coalesce(max(projected_through), 0) from order_query.balance_progress
            where namespace = :namespace
            """.trimIndent()

        outer.executeWithoutResult { transaction ->
            assertEquals(0L, jdbc.queryForObject(projectedThroughSql, f.parameters, Long::class.java))
            assertTrue(projection.applyNextPage(listOf(f.a)))
            assertEquals(0L, jdbc.queryForObject(projectedThroughSql, f.parameters, Long::class.java))
            assertProjectedBalance(projection, "u1", "QUOTE", 100, 0, through = 1)
            transaction.setRollbackOnly()
        }
        assertProjectedBalance(projection, "u1", "QUOTE", 100, 0, through = 1)
    }

    @Test
    fun `부분 정산과 잔량 반환의 분개를 같은 로그 위치에서도 순번대로 반영한다`() {
        val f = fixture(supportedOnlyA = true)
        val projection = balanceProjection(f)
        val seller = UserId("seller")
        val buyer = UserId("buyer")
        val base = f.a.market.baseAssetId
        val quote = f.a.market.quoteAssetId

        fun batch(
            sequence: Long,
            transaction: LedgerTransaction,
            position: Long = sequence * 32,
        ) = FundsLedgerBatch(f.namespace.fundsLineage, sequence, position, listOf(transaction))

        f.feed.applyLedgerPage(
            listOf(
                batch(1, OpeningBalance("buyer-quote", buyer, quote, Amount(1_000)).transaction("fund-buyer", Instant.EPOCH)),
                batch(2, OpeningBalance("seller-base", seller, base, Amount(1)).transaction("fund-seller", Instant.EPOCH)),
            ),
        )
        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertNull(projection.read(buyer.value, base.value).available)
        assertNull(projection.read(seller.value, quote.value).available)

        f.feed.applyLedgerPage(
            listOf(
                batch(3, balanceTransfer(seller, base, 1, LedgerTransactionType.RESERVE)),
                batch(4, balanceTransfer(buyer, quote, 300, LedgerTransactionType.RESERVE)),
            ),
        )
        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertProjectedBalance(projection, buyer.value, quote.value, 700, 300, through = 4)
        assertProjectedBalance(projection, buyer.value, base.value, 0, 0, through = 4)
        assertProjectedBalance(projection, seller.value, base.value, 0, 1, through = 4)
        assertProjectedBalance(projection, seller.value, quote.value, 0, 0, through = 4)

        f.owner.apply(f.input(1, side = Side.SELL, quantity = 1, userId = seller))
        val matching = assertNotNull(f.owner.apply(f.input(2, quantity = 3, userId = buyer)).result)
        val settlement =
            f
                .settlement(matching)
                .fills
                .single()
                .transaction
        f.feed.applyLedgerPage(listOf(batch(5, settlement)))
        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertProjectedBalance(projection, buyer.value, quote.value, 700, 200, through = 5)
        assertProjectedBalance(projection, buyer.value, base.value, 1, 0, through = 5)
        assertProjectedBalance(projection, seller.value, base.value, 0, 0, through = 5)
        assertProjectedBalance(projection, seller.value, quote.value, 100, 0, through = 5)

        val release = batch(6, balanceTransfer(buyer, quote, 200, LedgerTransactionType.RELEASE), position = 160)
        f.feed.applyLedgerPage(listOf(release))
        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertFalse(projection.applyNextPage(listOf(f.a)))
        assertProjectedBalance(projection, buyer.value, quote.value, 900, 0, through = 6)
        assertProjectedBalance(projection, buyer.value, base.value, 1, 0, through = 6)
        assertProjectedBalance(projection, seller.value, quote.value, 100, 0, through = 6)

        f.feed.applyLedgerPage(listOf(batch(7, balanceTransfer(buyer, quote, 100, LedgerTransactionType.RESERVE))))
        assertTrue(projection.applyNextPage(listOf(f.a)))
        assertProjectedBalance(projection, buyer.value, quote.value, 800, 100, through = 7)
        assertProjectedBalance(projection, buyer.value, base.value, 1, 0, through = 7)
    }

    @Test
    fun `잔고 반영 순번 쓰기가 실패하면 돈과 순번을 함께 되돌리고 이어 적용한다`() {
        val f = fixture(supportedOnlyA = true)
        val projection = balanceProjection(f)
        f.feed.applyLedgerPage(listOf(f.ledgerBatch(1)))
        jdbc.jdbcTemplate.execute(
            """
            create function order_query.reject_balance_progress() returns trigger language plpgsql as $$
            begin
                raise exception 'balance cursor write failed' using errcode = '08006';
            end
            $$
            """.trimIndent(),
        )
        jdbc.jdbcTemplate.execute(
            """
            create trigger reject_balance_progress before insert or update on order_query.balance_progress
            for each row execute function order_query.reject_balance_progress()
            """.trimIndent(),
        )
        try {
            assertFailsWith<OrderQueryUnavailableException> { projection.applyNextPage(listOf(f.a)) }
            val unchanged = projection.read("u1", "QUOTE")
            assertNull(unchanged.available)
            assertEquals(0L, unchanged.projectedThrough)
            assertEquals(1L, unchanged.ledgerThrough)
        } finally {
            jdbc.jdbcTemplate.execute("drop trigger reject_balance_progress on order_query.balance_progress")
            jdbc.jdbcTemplate.execute("drop function order_query.reject_balance_progress()")
        }
        val first = f.reopen()
        val second = f.reopen()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val applied =
                pool
                    .invokeAll(
                        listOf(
                            Callable { balanceProjection(first).applyNextPage(listOf(f.a)) },
                            Callable { balanceProjection(second).applyNextPage(listOf(f.a)) },
                        ),
                    ).map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, applied.count { it })
        } finally {
            pool.shutdownNow()
        }
        assertProjectedBalance(projection, "u1", "QUOTE", 100, 0, through = 1)
    }

    @Test
    fun `손상된 분개는 잔고만 막고 이미 확인한 주문 조회 상태는 유지한다`() {
        val f = fixture(supportedOnlyA = true)
        f.verify(0, 0)
        val projection = balanceProjection(f)
        f.feed.applyLedgerPage(listOf(f.ledgerBatch(1), f.ledgerBatch(2)))
        jdbc.update(
            """
            update order_query.funds_ledger_batch set transactions =
                jsonb_set(transactions, '{0,postings,0,amount}', '"200"'::jsonb)
            where namespace = :namespace and sequence = 2
            """.trimIndent(),
            f.parameters,
        )
        val malformed = assertFailsWith<OrderQueryLedgerException> { projection.applyNextPage(listOf(f.a)) }
        assertEquals(OrderQueryRecoveryFailure.LEDGER_MISMATCH, malformed.reason)
        assertEquals(0L, projection.read("u1", "QUOTE").projectedThrough)
        assertNull(projection.read("u1", "QUOTE").available)
        assertEquals(OrderQueryLifecycle.READY, f.feed.progress().lifecycle)

        val incomplete = fixture(supportedOnlyA = true)
        val incompleteProjection = balanceProjection(incomplete)
        incomplete.verify(0, 0)
        incomplete.feed.applyLedgerPage(listOf(incomplete.ledgerBatch(1), incomplete.ledgerBatch(2)))
        jdbc.update("delete from order_query.funds_ledger_batch where namespace = :namespace and sequence = 1", incomplete.parameters)
        val gap = assertFailsWith<OrderQueryLedgerException> { incompleteProjection.applyNextPage(listOf(incomplete.a)) }
        assertEquals(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, gap.reason)
        assertEquals(0L, incompleteProjection.read("u2", "QUOTE").projectedThrough)
        assertEquals(OrderQueryLifecycle.READY, incomplete.feed.progress().lifecycle)
    }

    @Test
    fun `범위를 넘는 잔고를 감지하면 마지막으로 반영한 잔고와 순번을 유지한다`() {
        val f = fixture(supportedOnlyA = true)
        f.verify(0, 0)
        val projection = balanceProjection(f)
        f.feed.applyLedgerPage(listOf(f.ledgerBatch(1, amount = Long.MAX_VALUE)))
        assertTrue(projection.applyNextPage(listOf(f.a)))
        val extraOpening = OpeningBalance("extra", UserId("u1"), AssetId("QUOTE"), Amount(1))
        val extra = FundsLedgerBatch(f.namespace.fundsLineage, 2, 64, listOf(extraOpening.transaction("extra", Instant.EPOCH)))
        f.feed.applyLedgerPage(listOf(extra))

        assertFailsWith<OrderQueryInconsistentException> { projection.applyNextPage(listOf(f.a)) }
        assertProjectedBalance(projection, "u1", "QUOTE", Long.MAX_VALUE, 0, through = 1)
        assertEquals(2L, projection.read("u1", "QUOTE").ledgerThrough)
        assertEquals(OrderQueryLifecycle.READY, f.feed.progress().lifecycle)
    }

    private fun balanceProjection(
        fixture: Fixture,
        transactionManager: DataSourceTransactionManager = DataSourceTransactionManager(requireNotNull(jdbc.jdbcTemplate.dataSource)),
    ): PostgresBalanceProjection {
        val projection = PostgresBalanceProjection(fixture.query, fixture.feed, jdbc)
        val advice =
            TransactionInterceptor().apply {
                setTransactionManager(transactionManager)
                setTransactionAttributeSource(AnnotationTransactionAttributeSource())
            }
        val factory = ProxyFactory(projection)
        factory.addAdvice(advice)
        return factory.proxy as PostgresBalanceProjection
    }

    private fun assertProjectedBalance(
        projection: PostgresBalanceProjection,
        userId: String,
        assetId: String,
        available: Long,
        reserved: Long,
        through: Long,
    ) {
        val result = projection.read(userId, assetId)
        assertEquals(available, result.available)
        assertEquals(reserved, result.reserved)
        assertEquals(through, result.projectedThrough)
    }

    private fun balanceTransfer(
        userId: UserId,
        assetId: AssetId,
        amount: Long,
        type: LedgerTransactionType,
    ): LedgerTransaction {
        val account = "USER:${userId.value}:${assetId.value}"
        val debitAccount = if (type == LedgerTransactionType.RESERVE) "AVAILABLE" else "HOLD"
        val creditAccount = if (type == LedgerTransactionType.RESERVE) "HOLD" else "AVAILABLE"
        return LedgerTransaction(
            "$type-$userId",
            "$type:$userId",
            type,
            Instant.EPOCH,
            listOf(
                LedgerPosting("$account:$debitAccount", assetId, DEBIT, Amount(amount)),
                LedgerPosting("$account:$creditAccount", assetId, CREDIT, Amount(amount)),
            ),
        )
    }

    private fun durableLifecycle(f: Fixture): String =
        jdbc.queryForObject(
            "select lifecycle from order_query.query_progress where namespace = :namespace",
            f.parameters,
            String::class.java,
        )!!

    private fun rejectLifecycleWrites(action: () -> Unit) {
        jdbc.jdbcTemplate.execute(
            """
            create function order_query.reject_lifecycle() returns trigger language plpgsql as '
            begin raise exception ''injected lifecycle failure''; end';
            """.trimIndent(),
        )
        jdbc.jdbcTemplate.execute(
            "create trigger reject_lifecycle before update of lifecycle on order_query.query_progress " +
                "for each row execute function order_query.reject_lifecycle()",
        )
        try {
            action()
        } finally {
            jdbc.jdbcTemplate.execute("drop trigger reject_lifecycle on order_query.query_progress")
            jdbc.jdbcTemplate.execute("drop function order_query.reject_lifecycle()")
        }
    }

    @Test
    fun `시장가 매수는 금액형 원문과 종료 이유를 보존하고 정산 전 수수료를 확정하지 않는다`() {
        val f =
            fixture(
                settlementEnabled = true,
                fees = MakerTakerFeeRates(FeeRate.ZERO, FeeRate(10_000)),
                marketOrderProtectionBps = 1_000,
            )
        val firstMaker = f.input(1, side = Side.SELL, quantity = 1, price = 100)
        val secondMaker = f.input(2, side = Side.SELL, quantity = 1, price = 110)
        val buyer = f.input(3, quantity = null, price = null, orderType = OrderType.MARKET, quoteBudget = 300)
        val results =
            listOf(firstMaker, secondMaker, buyer).map { input ->
                f.admit(input)
                val result = assertNotNull(f.owner.apply(input).result)
                f.match(result)
                result
            }
        f.verify(3, 3)

        val record = assertNotNull(f.read(buyer).record)
        assertNull(record.price)
        assertNull(record.initialQuantity)
        assertNull(record.remainingQuantity)
        assertEquals(300L, record.quoteBudget)
        assertEquals(2L, record.filledQuantity)
        assertEquals(210L, record.executedQuoteAmount)
        assertEquals(88L, record.unusedQuoteBudget)
        assertEquals(OrderQueryOrderState.TERMINATED, record.state)
        assertEquals("NO_LIQUIDITY", record.terminationReason?.name)
        assertEquals(OrderQueryFinancialStatus.PENDING, record.financialStatus)
        val pendingFills = f.readFills(buyer)
        assertTrue(pendingFills.fills.all { it.chargedFee == null })
        assertNull(pendingFills.settledFeeTotal)

        for (result in results) f.feed.applySettlement(f.settlement(result, takerFee = 1))
        repeat(3) { f.feed.applyFinancial(f.watermark(3)) }
        val reopened = f.reopen()
        val applied = assertNotNull(reopened.read(buyer).record)
        assertEquals(OrderQueryFinancialStatus.APPLIED, applied.financialStatus)
        assertEquals(record.copy(financialThrough = 3), applied)
        val settledFills = reopened.readFills(buyer)
        assertEquals(OrderChargedFee(amount = "2", assetId = "QUOTE"), settledFills.settledFeeTotal)
        assertEquals(listOf(100L, 110L), assertNotNull(settledFills.fills).map { it.price })
        val beforeRetry = reopened.feed.progress()
        reopened.match(results.last())
        assertEquals(beforeRetry, reopened.feed.progress())
    }

    @Test
    fun `시장가 매도 잔량과 빈 주문장의 매수 예산은 전량 체결로 표시하지 않는다`() {
        val f = fixture(settlementEnabled = true, marketOrderProtectionBps = 1_000)
        val maker = f.input(1, quantity = 1)
        val seller = f.input(2, side = Side.SELL, quantity = 3, price = null, orderType = OrderType.MARKET)
        for (input in listOf(maker, seller)) {
            f.admit(input)
            val result = assertNotNull(f.owner.apply(input).result)
            f.match(result)
            f.feed.applySettlement(f.settlement(result))
        }
        f.verify(2, 2)
        val sellRecord = assertNotNull(f.read(seller).record)
        assertNull(sellRecord.price)
        assertEquals(3L, sellRecord.initialQuantity)
        assertEquals(1L, sellRecord.filledQuantity)
        assertEquals(0L, sellRecord.remainingQuantity)
        assertEquals(2L, sellRecord.cancelledQuantity)
        assertEquals(OrderQueryOrderState.TERMINATED, sellRecord.state)
        assertEquals("NO_LIQUIDITY", sellRecord.terminationReason?.name)
        repeat(2) { f.feed.applyFinancial(f.watermark(2)) }
        assertEquals(
            OrderQueryFinancialStatus.APPLIED,
            f
                .reopen()
                .read(seller)
                .record!!
                .financialStatus,
        )

        val emptyBuy = f.input(3, quantity = null, price = null, orderType = OrderType.MARKET, quoteBudget = 100)
        f.admit(emptyBuy)
        val emptyResult = assertNotNull(f.owner.apply(emptyBuy).result)
        f.match(emptyResult)
        f.feed.applySettlement(f.settlement(emptyResult))
        f.feed.applyFinancial(f.watermark(3))
        val emptyRecord = assertNotNull(f.read(emptyBuy).record)
        assertEquals(OrderQueryOrderState.TERMINATED, emptyRecord.state)
        assertEquals(0L, emptyRecord.filledQuantity)
        assertEquals(100L, emptyRecord.unusedQuoteBudget)
        assertNull(emptyRecord.initialQuantity)
        assertNull(emptyRecord.referencePrice)
        assertEquals(OrderQueryFinancialStatus.APPLIED, emptyRecord.financialStatus)
    }

    @Test
    fun `접수 당시 정책이 다른 두 주문의 원본과 확정 수수료를 재개방 뒤에도 구분한다`() {
        val f = fixture(settlementEnabled = true)
        val maker = f.policyOrder(1, Side.SELL, 7)
        val taker = f.policyOrder(2, Side.BUY, 8)
        f.verify(2, 2)
        f.admit(maker)
        val first = assertNotNull(f.owner.apply(maker).result)
        f.match(first)
        f.feed.applySettlement(f.settlement(first))
        f.admit(taker)
        val matched = assertNotNull(f.owner.apply(taker).result)
        f.match(matched)
        f.verify(2, 2)
        assertNull(
            f
                .readFills(maker)
                .fills
                .single()
                .chargedFee,
        )
        f.feed.applySettlement(f.settlement(matched, makerFee = 1, takerFee = 2))
        val reopened = f.reopen()
        assertEquals(OrderChargedFee("1", "QUOTE"), reopened.readFills(maker).settledFeeTotal)
        assertEquals(OrderChargedFee("2", "QUOTE"), reopened.readFills(taker).settledFeeTotal)
        val stored =
            jdbc.query(
                """select policy_version,terms_hash,canonical_context from order_query.order_policy_origin
                where namespace=:namespace order by admission_sequence""",
                f.parameters,
            ) { row, _ ->
                Triple(row.getLong(1), row.getString(2), PolicyCodec.decodeContext(row.getBytes(3)))
            }
        assertEquals(
            listOf(maker, taker).map { Triple(it.context.stamp!!.policyVersion, it.context.stamp!!.termsHash, it.context) },
            stored,
        )
        assertEquals(1L, reopened.admit(maker))
        assertEquals(4L, reopened.match(matched))
        assertEquals(
            7L,
            reopened
                .read(maker)
                .record
                ?.policy
                ?.stamp
                ?.policyVersion,
        )
        assertEquals(
            8L,
            reopened
                .read(taker)
                .record
                ?.policy
                ?.stamp
                ?.policyVersion,
        )
        jdbc.update(
            """update order_query.order_record set record_payload=jsonb_set(record_payload,'{policy,makerPpm}','123')
                where namespace=:namespace and admission_sequence=1""",
            f.parameters,
        )
        assertFailsWith<OrderQueryInconsistentException> { reopened.read(maker) }
        assertFailsWith<OrderQueryInconsistentException> { reopened.readFills(maker) }
    }

    @Test
    fun `같은 주문에 다른 유효 정책을 다시 결속한 결과도 보존한 승인과 다르면 거부한다`() {
        val f = fixture()
        val signed = f.policyOrder(1, Side.BUY, 7)
        val changed = f.policyOrder(1, Side.BUY, 8)
        f.admit(signed)
        val different = assertNotNull(f.owner.apply(changed).result)
        assertFailsWith<OrderQueryWriteConflictException> { f.match(different) }
        assertEquals(
            0L,
            f.feed
                .progress()
                .matchingThrough
                .getValue("A-QUOTE"),
        )
        assertEquals(0L, f.receiptCount("MATCHING", 1))
        assertEquals(OrderQueryLifecycle.BLOCKED, f.feed.progress().lifecycle)
    }

    private fun Fixture.policyOrder(
        sequence: Long,
        side: Side,
        version: Long,
    ): FundsOrderDispatch {
        val tick = if (version == 7L) 1L else 10L
        val tier = if (version == 7L) FeeTier.NORMAL else FeeTier.of("FIFTH")
        val rate = FeeRate(if (version == 7L) 10000L else 20000L)
        val rules = OrderRules(listOf(PriceTickBand(tick, tick)), 1, 1_000_000)
        val context =
            a.copy(
                market = a.market.copy(priceTick = tick, rules = rules),
                feePolicySnapshot = TradingFeePolicySnapshot(FeeProductType.SPOT, tier, version, MakerTakerFeeRates(rate, rate)),
                stamp = PolicyStamp(7, version, version, 1, tier.name, true, "SPOT", "1".repeat(64), "2".repeat(64), "0".repeat(64)),
            )
        val source = input(sequence, side, quantity = 1, market = context)
        return source.copy(context = PolicyOrigin.bind(context, source.order, namespace.fundsLineage, sequence, sequence))
    }

    private fun fixture(
        supportedOnlyA: Boolean = false,
        aMarketName: String = "A-QUOTE",
        sourceIdentity: String? = null,
        settlementEnabled: Boolean = false,
        fees: MakerTakerFeeRates = MakerTakerFeeRates(FeeRate.ZERO, FeeRate.ZERO),
        marketOrderProtectionBps: Int? = null,
    ): Fixture {
        val funds = ClusterLineage(identities.incrementAndGet(), 42)
        val matching = ClusterLineage(43, 44)
        val feePolicy = TradingFeePolicySnapshot(FeeProductType.SPOT, FeeTier.NORMAL, 1, fees)
        val a =
            TradingMarketContext(
                MarketDefinition(MarketId(aMarketName), AssetId("A"), AssetId("QUOTE"), 0, 1, 1, marketOrderProtectionBps),
                feePolicy,
                0,
            )
        val b = TradingMarketContext(MarketDefinition(MarketId("B-QUOTE"), AssetId("B"), AssetId("QUOTE"), 0, 1, 1), feePolicy, 1)
        val contexts = listOf(a, b)
        val manifest =
            TradingClusterManifest(funds, "query-feed-test", "0".repeat(64), "1".repeat(64), 7, contexts, TradingResourceLimits())
        val topology = TradingRoleTopology(manifest, contexts.map { TradingMarketAssignment(it.market.marketId, matching, 1) })
        val declaration =
            TradingRoleDeclaration(
                TradingServiceRole.MATCHING,
                matching,
                7,
                contexts,
                contexts.associate {
                    it.market.marketId to
                        1L
                },
            )
        val configuration = MatchingIntakeConfiguration(topology, declaration, inputContractVersion = 2)
        val owner = ReservedMatchingState(configuration).also { it.initialize() }
        val namespace = OrderQueryNamespace(funds, (if (supportedOnlyA) listOf(a) else contexts).map { it.market.marketId.value }.toSet())
        return Fixture(
            namespace,
            contexts.associateBy { it.market.marketId.value },
            contexts.associate {
                it.market.marketId.value to
                    configuration.resultStream(it.market.marketId)
            },
            owner,
            sourceIdentity,
            settlementEnabled,
        )
    }

    private fun storeFillHistoryBeforeUpgrade(): Fixture {
        val f = fixture(settlementEnabled = true, fees = MakerTakerFeeRates(FeeRate(10_000), FeeRate(20_000)))
        val firstMaker = f.input(1, side = Side.SELL, quantity = 1)
        val secondMaker = f.input(2, side = Side.SELL)
        val taker = f.input(3, quantity = 2)
        for (input in listOf(firstMaker, secondMaker, taker)) {
            f.admit(input)
            val result = assertNotNull(f.owner.apply(input).result)
            f.match(result)
            val settlement = f.settlement(result, makerFee = 1, takerFee = 2)
            f.feed.applySettlement(settlement)
            assertEquals(result.resultSequence, f.reopen().feed.applySettlement(settlement))
        }
        val cancel = assertNotNull(f.owner.apply(f.cancel(secondMaker, 4)).result)
        f.match(cancel)
        f.feed.applySettlement(f.settlement(cancel))
        f.verify(3, 4)
        return f
    }

    private inner class Fixture(
        val namespace: OrderQueryNamespace,
        val contexts: Map<String, TradingMarketContext>,
        val streams: Map<String, MatchingResultStream>,
        val owner: ReservedMatchingState,
        val sourceIdentity: String?,
        val settlementEnabled: Boolean,
    ) {
        val a = contexts.values.single { it.ordinal == 0 }
        val b = contexts.values.single { it.ordinal == 1 }
        val parameters = mapOf("namespace" to "${namespace.fundsLineage.high}:${namespace.fundsLineage.low}")
        val query =
            PostgresOrderQueryStore(
                namespace,
                jdbc,
                DataSourceTransactionManager(jdbc.jdbcTemplate.dataSource!!),
            ).also { it.initialize() }
        val feed =
            PostgresOrderQueryFeedStore(query, jdbc).also {
                it.initialize("query-was", streams, contexts, sourceIdentity, settlementEnabled)
            }

        fun reopen() = Fixture(namespace, contexts, streams, owner, sourceIdentity, settlementEnabled)

        fun ledgerBatch(
            sequence: Long,
            position: Long = sequence * 32,
            amount: Long = sequence * 100,
        ): FundsLedgerBatch {
            val opening = OpeningBalance("open-$sequence", UserId("u$sequence"), AssetId("QUOTE"), Amount(amount))
            val transaction = opening.transaction("ledger-$sequence", Instant.EPOCH)
            return FundsLedgerBatch(namespace.fundsLineage, sequence, position, listOf(transaction))
        }

        fun verify(
            admissions: Long,
            resultsA: Long,
        ) = feed.verifySources(
            bounds(admissions),
            streams.mapValues { bounds(if (it.key == a.market.marketId.value) resultsA else 0) },
        )

        fun input(
            admission: Long,
            side: Side = Side.BUY,
            quantity: Long? = 3,
            market: TradingMarketContext = a,
            dispatch: Long = admission,
            marketAdmission: Long = dispatch,
            userId: UserId = UserId("u$admission"),
            price: Long? = 100,
            orderType: OrderType = OrderType.LIMIT,
            quoteBudget: Long? = null,
        ): FundsOrderDispatch {
            val order =
                OrderAdmissionInput(
                    market.market.marketId,
                    TradingIdentifiers.order(namespace.fundsLineage, admission),
                    userId,
                    side,
                    orderType,
                    if (orderType == OrderType.MARKET) TimeInForce.IOC else TimeInForce.GTC,
                    price?.let(::Price),
                    quantity?.let(::Quantity),
                    quoteBudget?.let(::Amount),
                )
            val requirement =
                OrderReservationCalculator(TradingFeeReserveCalculator()).calculate(
                    market.market,
                    side,
                    order.price,
                    order.quantity,
                    market.feePolicySnapshot,
                    orderType = orderType,
                    quoteBudget = order.quoteBudget,
                )
            val reservation =
                OrderReservation.create(
                    order.marketId,
                    order.orderId,
                    order.userId,
                    side,
                    order.price,
                    order.quantity,
                    requirement,
                    market.feePolicySnapshot,
                    orderType = orderType,
                    quoteBudget = order.quoteBudget,
                )
            val stream = streams.getValue(market.market.marketId.value)
            return FundsOrderDispatch(
                FundsDispatchStream(
                    stream.fundsLineage,
                    stream.matchingLineage,
                    stream.marketId,
                    stream.ownershipEpoch,
                    stream.configurationVersion,
                ),
                dispatch,
                admission,
                marketAdmission,
                order,
                reservation,
                market,
                inputContractVersion = 2,
            )
        }

        fun cancel(
            original: FundsOrderDispatch,
            sequence: Long,
        ) = original.copy(
            dispatchSequence = sequence,
            cancel =
                FundsCancelDispatch(
                    TradingIdentifiers.cancel(namespace.fundsLineage, 1),
                    RequestToken(original.order.userId, 0, 1, 1),
                    1,
                    original.dispatchSequence,
                ),
        )

        fun watermark(through: Long) = MatchingFundsSettledAck(streams.getValue(a.market.marketId.value), through, a)

        fun admit(input: FundsOrderDispatch) = feed.applyAdmission(input, admissionBytes(input))

        fun match(result: MatchingResultEnvelope) = feed.applyMatching(result, resultBytes(result))

        fun admissionBytes(input: FundsOrderDispatch) = SplitOrderDeliveryCodec(2).encode(0, SplitOrderDeliveryCommand.Apply(input))

        fun resultBytes(result: MatchingResultEnvelope) = SplitResultDeliveryCodec(2).encode(0, SplitResultDeliveryCommand.Apply(result))

        fun settlement(
            result: MatchingResultEnvelope,
            occurredAt: Instant = Instant.ofEpochMilli(1_765_000_000_123),
            makerFee: Long = 0,
            takerFee: Long = 0,
        ): SettlementFact {
            val market = contexts.getValue(result.stream.marketId.value)
            val base = market.market.baseAssetId
            val quote = market.market.quoteAssetId
            val fills =
                result.events.filterIsInstance<TradeExecuted>().map { trade ->
                    val taker = trade.takerUserId.value
                    val maker = trade.makerUserId.value
                    val buyer = if (trade.side == Side.BUY) taker else maker
                    val seller = if (trade.side == Side.BUY) maker else taker
                    val buyFee = if (trade.side == Side.BUY) takerFee else makerFee
                    val sellFee = if (trade.side == Side.BUY) makerFee else takerFee
                    val notional = trade.price.value * trade.quantity.value
                    val quantity = Amount(trade.quantity.value)
                    val postings =
                        mutableListOf(
                            LedgerPosting("USER:$seller:${base.value}:HOLD", base, DEBIT, quantity),
                            LedgerPosting("USER:$seller:${quote.value}:AVAILABLE", quote, CREDIT, Amount(notional - sellFee)),
                            LedgerPosting("USER:$buyer:${quote.value}:HOLD", quote, DEBIT, Amount(notional + buyFee)),
                            LedgerPosting("USER:$buyer:${base.value}:AVAILABLE", base, CREDIT, quantity),
                        )
                    val revenue = buyFee + sellFee
                    if (revenue > 0) {
                        postings.add(LedgerPosting("SYSTEM:${quote.value}:FEE_REVENUE", quote, CREDIT, Amount(revenue)))
                    }
                    val transaction =
                        LedgerTransaction(
                            TradingIdentifiers.settlement(namespace.fundsLineage, market.ordinal, trade.engineSequence),
                            "MATCHING:${trade.marketId.value}:${trade.engineSequence}",
                            LedgerTransactionType.SETTLEMENT,
                            occurredAt,
                            postings,
                        )
                    SettledTrade(trade, transaction, Amount(makerFee), Amount(takerFee))
                }
            return SettlementFact(result.stream, result.resultSequence, fills)
        }

        fun settlementTransactionCount(): Long =
            jdbc.queryForObject(
                "select count(*) from order_query.settlement_transaction where namespace = :namespace",
                parameters,
                Long::class.java,
            )!!

        fun settlementPostingCount(): Long =
            jdbc.queryForObject(
                "select count(*) from order_query.settlement_posting where namespace = :namespace",
                parameters,
                Long::class.java,
            )!!

        fun read(input: FundsOrderDispatch) = query.read(input.order.marketId.value, input.order.orderId.value)

        fun readFills(
            input: FundsOrderDispatch,
            limit: Int = 50,
            after: OrderFillCursor? = null,
        ) = query.readFills(input.order.marketId.value, input.order.orderId.value, minAdmissionSequence = 0, limit = limit, after = after)

        fun updatedAt(input: FundsOrderDispatch): Instant =
            jdbc.queryForObject(
                "select updated_at from order_query.order_record where namespace = :namespace and order_id = :orderId",
                parameters + ("orderId" to input.order.orderId.value),
            ) { row, _ -> row.getTimestamp("updated_at").toInstant() }!!

        fun receiptCount(
            kind: String,
            sequence: Long,
        ): Long =
            jdbc.queryForObject(
                """
                select count(*) from order_query.source_receipt
                where namespace = :namespace and source_kind = :kind and source_sequence = :sequence
                """.trimIndent(),
                parameters + mapOf("kind" to kind, "sequence" to sequence),
                Long::class.java,
            )!!

        fun raw(
            kind: String,
            key: String,
            sequence: Long,
        ): ByteArray =
            jdbc.queryForObject(
                """
                select canonical_payload from order_query.source_receipt
                where namespace = :namespace and source_kind = :kind and source_key = :key and source_sequence = :sequence
                """.trimIndent(),
                parameters + mapOf("kind" to kind, "key" to key, "sequence" to sequence),
                ByteArray::class.java,
            )!!
    }

    private fun dataSource() = DriverManagerDataSource(database.jdbcUrl, database.username, database.password)

    private fun bounds(
        issued: Long,
        retired: Long = 0,
        genesis: Boolean = true,
    ) = OrderQuerySourceBounds(issued, retired, genesis)
}
