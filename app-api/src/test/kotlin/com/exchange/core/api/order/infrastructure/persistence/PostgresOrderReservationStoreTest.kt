package com.exchange.core.api.order.infrastructure.persistence

import com.exchange.core.api.config.LedgerPersistenceConfig
import com.exchange.core.api.order.application.port.OrderReservationAlreadyExistsException
import com.exchange.core.api.order.application.port.OrderReservationNotFoundException
import com.exchange.core.api.order.application.port.OrderReservationStore
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeRemainder
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.order.OrderReservationStatus
import com.exchange.core.order.Side
import com.exchange.core.order.reservation.OrderReservation
import com.exchange.core.order.reservation.ReservationRequirement
import com.exchange.core.order.reservation.ReservedQuantityOrder
import com.exchange.core.support.LegacyPersistenceTestApplication
import com.exchange.core.support.PostgresTestConfiguration
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ContextConfiguration
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * 실제 PostgreSQL에서 주문 예약의 저장·조회·변경과 중복 거절을 검증한다.
 * 체결 후 수수료 소수 나머지도 DB 업데이트와 재조회를 거쳐 보존되는지 확인한다.
 * 테스트 메서드마다 테스트 트랜잭션을 롤백하여 변경한 예약 데이터를 되돌린다.
 *
 * 공통 PostgreSQL 설정을 사용하되, 클래스 종료 시 context와 컨테이너를 닫아 다른 클래스와 격리한다.
 */
@ContextConfiguration(classes = [LegacyPersistenceTestApplication::class])
@DataJpaTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "exchange.ledger.persistence.enabled=true",
    ],
)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(LedgerPersistenceConfig::class, PostgresTestConfiguration::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PostgresOrderReservationStoreTest {
    private val feeFreePolicySnapshot =
        TradingFeePolicySnapshot(
            productType = FeeProductType.SPOT,
            feeTier = FeeTier.NORMAL,
            scheduleVersion = 1,
            feeRates =
                MakerTakerFeeRates(
                    makerFeeRate = FeeRate.ZERO,
                    takerFeeRate = FeeRate.ZERO,
                ),
        )

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var store: OrderReservationStore

    @Autowired private lateinit var dataSource: DataSource

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("delete from order_reservations")
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `V8 migration은 기존 예약을 보존하고 반환액을 추측하지 않는다`() {
        val schema = "issue73_migration"
        try {
            Flyway
                .configure()
                .dataSource(dataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .target("7")
                .load()
                .migrate()
            for (status in listOf("ACTIVE", "SETTLED", "RELEASED")) {
                jdbcTemplate.update(
                    """
                    insert into $schema.order_reservations (
                        market_id, order_id, user_id, side, asset_id, limit_price,
                        initial_quantity, remaining_quantity, reserved_amount, remaining_amount,
                        fee_product_type, fee_tier, fee_schedule_version, maker_fee_rate_ppm, taker_fee_rate_ppm,
                        initial_fee_reserve_amount, remaining_fee_reserve_amount, fee_remainder_numerator, status
                    ) values ('BTC-KRW', ?, 'user-1', 'BUY', 'KRW', 100, 3, ?, 300, ?,
                        'SPOT', 'NORMAL', 1, 0, 0, 0, 0, 0, ?)
                    """.trimIndent(),
                    status,
                    if (status == "SETTLED") 0 else 2,
                    if (status == "ACTIVE") 200 else 0,
                    status,
                )
            }
            val before = jdbcTemplate.queryForList("select * from $schema.order_reservations order by order_id")
            // V7→V8만 검증한다. 이후 마이그레이션이 공용 스키마까지 다시 만들지 않게 범위를 고정한다.
            Flyway
                .configure()
                .dataSource(dataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .target("8")
                .load()
                .migrate()
            val after = jdbcTemplate.queryForList("select * from $schema.order_reservations order by order_id")
            assertEquals(before, after.map { it.filterKeys { key -> key != "released_amount" } })
            assertEquals(listOf(null, null, null), after.map { it["released_amount"] })
            jdbcTemplate.update("update $schema.order_reservations set released_amount = 200 where status = 'RELEASED'")
            for ((status, amount) in listOf("ACTIVE" to 1, "SETTLED" to 1, "RELEASED" to 0, "RELEASED" to 301)) {
                assertFailsWith<DataIntegrityViolationException> {
                    jdbcTemplate.update("update $schema.order_reservations set released_amount = ? where status = ?", amount, status)
                }
            }
            assertEquals(
                200L,
                jdbcTemplate.queryForObject(
                    "select released_amount from $schema.order_reservations where status = 'RELEASED'",
                    Long::class.java,
                ),
            )
        } finally {
            jdbcTemplate.execute("drop schema if exists $schema cascade")
        }
    }

    @Test
    fun `이미 반환한 예약을 저장하면 반환액을 조회에서도 보존한다`() {
        val released = reservation().release()
        store.create(released)
        assertEquals(released, store.find(released.marketId, released.orderId))
        assertEquals(released.remainingQuantity, store.findForUpdate(released.marketId, released.orderId)!!.remainingQuantity)
        assertEquals(released.releasedAmount, store.findForUpdate(released.marketId, released.orderId)!!.releasedAmount)
    }

    @Test
    fun `주문 동결 정보를 저장하고 조회한다`() {
        val reservation = reservation()

        store.create(reservation)

        val saved =
            store.find(
                marketId = reservation.marketId,
                orderId = reservation.orderId,
            )

        assertEquals(reservation, saved)
    }

    @Test
    fun `존재하지 않는 주문 동결 정보를 조회하면 null을 반환한다`() {
        val saved =
            store.find(
                marketId = MarketId("BTC-KRW"),
                orderId = OrderId("missing-order"),
            )

        assertNull(saved)
    }

    @Test
    fun `같은 marketId와 orderId는 중복 저장할 수 없다`() {
        val reservation = reservation()

        store.create(reservation)

        val error =
            assertFailsWith<OrderReservationAlreadyExistsException> {
                store.create(reservation)
            }

        assertEquals(reservation.marketId, error.marketId)
        assertEquals(reservation.orderId, error.orderId)
    }

    @Test
    fun `같은 orderId라도 marketId가 다르면 저장할 수 있다`() {
        val btcReservation =
            reservation(
                marketId = MarketId("BTC-KRW"),
                orderId = OrderId("order-1"),
            )

        val ethReservation =
            reservation(
                marketId = MarketId("ETH-KRW"),
                orderId = OrderId("order-1"),
            )

        store.create(btcReservation)
        store.create(ethReservation)

        assertEquals(
            btcReservation,
            store.find(
                marketId = btcReservation.marketId,
                orderId = btcReservation.orderId,
            ),
        )

        assertEquals(
            ethReservation,
            store.find(
                marketId = ethReservation.marketId,
                orderId = ethReservation.orderId,
            ),
        )
    }

    @Test
    fun `주문 동결 정보를 잠금 조회한다`() {
        val reservation = reservation()

        store.create(reservation)

        val locked =
            store.findForUpdate(
                marketId = reservation.marketId,
                orderId = reservation.orderId,
            )

        assertEquals(reservation, locked)
    }

    @Test
    fun `주문 동결 정보를 업데이트한다`() {
        val reservation = reservation()
        store.create(reservation)

        val released = reservation.release()

        store.update(released)

        assertEquals(
            released,
            store.find(
                marketId = reservation.marketId,
                orderId = reservation.orderId,
            ),
        )
    }

    @Test
    fun `존재하지 않는 주문 동결 정보는 업데이트할 수 없다`() {
        val reservation = reservation()

        val error =
            assertFailsWith<OrderReservationNotFoundException> {
                store.update(reservation)
            }

        assertEquals(reservation.marketId, error.marketId)
        assertEquals(reservation.orderId, error.orderId)
    }

    @Test
    fun `부분 체결된 주문 동결 정보를 업데이트한다`() {
        val reservation = reservation()
        store.create(reservation)

        val partiallyFilled =
            reservation.copy(
                order = (reservation.order as ReservedQuantityOrder).withRemainingQuantity(Quantity(3)),
                remainingAmount = Amount(300),
            )

        store.update(partiallyFilled)

        val saved =
            store.find(
                marketId = reservation.marketId,
                orderId = reservation.orderId,
            )

        assertEquals(partiallyFilled, saved)
    }

    @Test
    fun `전량 체결된 주문 동결 정보를 SETTLED로 업데이트한다`() {
        val reservation = reservation()
        store.create(reservation)

        val settled =
            reservation.copy(
                order = (reservation.order as ReservedQuantityOrder).withRemainingQuantity(Quantity.ZERO),
                remainingAmount = Amount.ZERO,
                status = OrderReservationStatus.SETTLED,
            )

        store.update(settled)

        val saved =
            store.find(
                marketId = reservation.marketId,
                orderId = reservation.orderId,
            )

        assertEquals(settled, saved)
    }

    @Test
    fun `수수료 정책과 수수료 예약액을 저장하고 조회한다`() {
        val feePolicySnapshot =
            TradingFeePolicySnapshot(
                productType = FeeProductType.SPOT,
                feeTier = FeeTier.NORMAL,
                scheduleVersion = 1,
                feeRates =
                    MakerTakerFeeRates(
                        makerFeeRate = FeeRate(5_000),
                        takerFeeRate = FeeRate(10_000),
                    ),
            )

        val reservation =
            OrderReservation.create(
                marketId = MarketId("BTC-KRW"),
                orderId = OrderId("order-with-fee"),
                userId = UserId("user-1"),
                side = Side.BUY,
                limitPrice = Price(100),
                quantity = Quantity(5),
                requirement =
                    ReservationRequirement(
                        assetId = AssetId("KRW"),
                        tradeReserveAmount = Amount(500),
                        feeReserveAmount = Amount(5),
                    ),
                feePolicySnapshot = feePolicySnapshot,
            )

        store.create(reservation)

        val saved =
            requireNotNull(
                store.find(
                    marketId = reservation.marketId,
                    orderId = reservation.orderId,
                ),
            )

        assertEquals(
            feePolicySnapshot,
            saved.feePolicySnapshot,
        )
        assertEquals(
            Amount(5),
            saved.initialFeeReserveAmount,
        )
        assertEquals(
            Amount(5),
            saved.remainingFeeReserveAmount,
        )
        assertEquals(
            Amount(505),
            saved.reservedAmount,
        )
        assertEquals(
            Amount(505),
            saved.remainingAmount,
        )
    }

    @Test
    fun `부분 체결 후 수수료 소수 나머지를 업데이트하고 조회한다`() {
        val feePolicySnapshot =
            TradingFeePolicySnapshot(
                productType = FeeProductType.SPOT,
                feeTier = FeeTier.NORMAL,
                scheduleVersion = 1,
                feeRates =
                    MakerTakerFeeRates(
                        makerFeeRate = FeeRate(10_000),
                        takerFeeRate = FeeRate(10_000),
                    ),
            )

        val reservation =
            OrderReservation.create(
                marketId = MarketId("BTC-KRW"),
                orderId = OrderId("order-with-fee-remainder"),
                userId = UserId("user-1"),
                side = Side.BUY,
                limitPrice = Price(51),
                quantity = Quantity(5),
                requirement =
                    ReservationRequirement(
                        assetId = AssetId("KRW"),
                        tradeReserveAmount = Amount(255),
                        feeReserveAmount = Amount(3),
                    ),
                feePolicySnapshot = feePolicySnapshot,
            )

        store.create(reservation)

        val partiallyFilled =
            reservation.copy(
                order = (reservation.order as ReservedQuantityOrder).withRemainingQuantity(Quantity(4)),
                remainingAmount = Amount(207),
                feeRemainder = FeeRemainder(510_000),
            )

        // 객체에 반영한 나머지를 DB에 저장한 뒤 다시 읽어 검증한다.
        store.update(partiallyFilled)

        val saved =
            requireNotNull(
                store.find(
                    marketId = reservation.marketId,
                    orderId = reservation.orderId,
                ),
            )

        assertEquals(
            FeeRemainder(510_000),
            saved.feeRemainder,
        )
        assertEquals(
            partiallyFilled,
            saved,
        )
    }

    private fun reservation(
        marketId: MarketId = MarketId("BTC-KRW"),
        orderId: OrderId = OrderId("order-1"),
    ): OrderReservation =
        OrderReservation.create(
            marketId = marketId,
            orderId = orderId,
            userId = UserId("user-1"),
            side = Side.BUY,
            limitPrice = Price(100),
            quantity = Quantity(5),
            requirement =
                ReservationRequirement(
                    assetId = AssetId("KRW"),
                    amount = Amount(500),
                ),
            feePolicySnapshot = feeFreePolicySnapshot,
        )
}
