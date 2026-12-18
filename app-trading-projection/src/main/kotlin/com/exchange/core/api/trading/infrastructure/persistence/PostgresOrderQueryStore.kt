package com.exchange.core.api.trading.infrastructure.persistence

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.fill.OrderFillCursor
import com.exchange.core.api.trading.application.model.fill.OrderFillQuerySnapshot
import com.exchange.core.api.trading.application.model.market.LatestSettledTrade
import com.exchange.core.api.trading.application.model.market.LatestSettledTradeSnapshot
import com.exchange.core.api.trading.application.model.order.OrderListQuerySnapshot
import com.exchange.core.api.trading.application.model.order.OrderQueryBatch
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.model.order.OrderQueryRecord
import com.exchange.core.api.trading.application.model.order.OrderQuerySnapshot
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryStore
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.infrastructure.persistence.query.OrderQueryDatabase
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

/** 공용 RDB의 조회 테이블만 사용하며 금융·매칭 상태를 계산하거나 갱신하지 않는다. */
class PostgresOrderQueryStore(
    override val namespace: OrderQueryNamespace,
    private val jdbc: NamedParameterJdbcTemplate,
    transactionManager: PlatformTransactionManager,
) : OrderQueryStore {
    internal val database = OrderQueryDatabase(namespace, jdbc, transactionManager)
    private val codec = database.records
    private val namespaceParameters = database.namespaceParameters
    private val fills = PostgresOrderFillReader(jdbc, database.namespaceKey)

    fun suspendSourceReads() = database.suspendSourceReads()

    override fun initialize() = database.initialize()

    override fun observe(observedRevision: Long) = database.observe(observedRevision)

    override fun transitionLifecycle(lifecycle: OrderQueryLifecycle) = database.transitionLifecycle(lifecycle)

    override fun apply(batch: OrderQueryBatch): Long = database.apply(batch)

    override fun read(
        marketId: String,
        orderId: String,
    ): OrderQuerySnapshot =
        try {
            jdbc
                .query(
                    """
                    select p.*, r.market_id, r.order_id, r.admission_sequence, r.market_admission_sequence, r.record_payload,
                        origin.canonical_context
                    from order_query.query_progress p
                    left join order_query.order_record r
                        on r.namespace = p.namespace and r.market_id = :marketId and r.order_id = :orderId
                    left join order_query.order_policy_origin origin
                        on origin.namespace=p.namespace and origin.admission_sequence=r.admission_sequence
                    where p.namespace = :namespace
                    """.trimIndent(),
                    namespaceParameters + mapOf("marketId" to marketId, "orderId" to orderId),
                ) { rows, _ ->
                    val progress = codec.progress(rows)
                    val record = if (rows.getString("record_payload") == null) null else codec.verifiedRecord(rows)
                    if (record != null && record.admissionSequence > progress.coveredAdmissionSequence) codec.inconsistent()
                    val lifecycle = database.sourceLifecycle(progress.lifecycle)
                    val readable = if (lifecycle == progress.lifecycle) progress else progress.copy(lifecycle = lifecycle)
                    OrderQuerySnapshot(readable, record)
                }.singleOrNull() ?: OrderQuerySnapshot(null, null)
        } catch (error: OrderQueryInconsistentException) {
            throw error
        } catch (_: DataAccessException) {
            throw OrderQueryUnavailableException("order query database read failed")
        } catch (_: Exception) {
            throw OrderQueryInconsistentException("stored order query state is inconsistent")
        }

    override fun readUserOrders(
        userId: String,
        maxAdmissionSequence: Long,
        maxRows: Int,
    ): OrderListQuerySnapshot =
        try {
            val parameters =
                namespaceParameters +
                    mapOf("userId" to userId, "maxAdmissionSequence" to maxAdmissionSequence, "maxRows" to maxRows)
            checkNotNull(
                jdbc.query<OrderListQuerySnapshot>(
                    """
                    select p.*, r.market_id, r.order_id, r.admission_sequence, r.market_admission_sequence, r.record_payload,
                        origin.canonical_context
                    from order_query.query_progress p
                    left join lateral (
                        select market_id, order_id, admission_sequence, market_admission_sequence, record_payload
                        from order_query.order_record
                        where namespace = p.namespace and record_payload ->> 'userId' = :userId
                            and admission_sequence <= :maxAdmissionSequence
                        order by admission_sequence desc
                        limit :maxRows
                    ) r on true
                    left join order_query.order_policy_origin origin
                        on origin.namespace=p.namespace and origin.admission_sequence=r.admission_sequence
                    where p.namespace = :namespace
                    order by r.admission_sequence desc
                    """.trimIndent(),
                    parameters,
                ) { rows ->
                    if (!rows.next()) return@query OrderListQuerySnapshot(progress = null, orders = emptyList())
                    val progress = codec.progress(rows)
                    val orders = ArrayList<OrderQueryRecord>()
                    do {
                        if (rows.getString("order_id") == null) break
                        val order = codec.verifiedRecord(rows)
                        if (order.admissionSequence > progress.coveredAdmissionSequence) codec.inconsistent()
                        orders.add(order)
                    } while (rows.next())
                    OrderListQuerySnapshot(progress.copy(lifecycle = database.sourceLifecycle(progress.lifecycle)), orders)
                },
            )
        } catch (error: DataAccessException) {
            throw OrderQueryUnavailableException("order list database read failed", error)
        }

    override fun readFills(
        marketId: String,
        orderId: String,
        minAdmissionSequence: Long,
        limit: Int,
        after: OrderFillCursor?,
    ): OrderFillQuerySnapshot =
        try {
            val order = read(marketId, orderId)
            fills.read(order, marketId, minAdmissionSequence, limit, after)
        } catch (error: OrderQueryInconsistentException) {
            throw error
        } catch (error: OrderQueryUnavailableException) {
            throw error
        } catch (error: DataAccessException) {
            throw OrderQueryUnavailableException("order fills database read failed", error)
        } catch (error: Exception) {
            throw OrderQueryInconsistentException("stored order fills are inconsistent", error)
        }

    override fun readLatestSettledTrade(marketId: String): LatestSettledTradeSnapshot? =
        try {
            jdbc
                .query(
                    """
                    select p.*, c.namespace is not null as settlement_enabled,
                        s.settlement_through, t.price, t.quantity, t.occurred_at
                    from order_query.query_progress p
                    left join order_query.feed_consumer c
                        on c.namespace = p.namespace and c.configuration_payload -> 'settlementEnabled' = 'true'::jsonb
                    left join order_query.feed_stream s on s.namespace = c.namespace and s.market_id = :marketId
                    left join lateral (
                        select price, quantity, occurred_at
                        from order_query.settlement_transaction
                        where namespace = s.namespace and market_id = s.market_id and result_sequence <= s.settlement_through
                        order by engine_sequence desc
                        limit 1
                    ) t on true
                    where p.namespace = :namespace
                    """.trimIndent(),
                    namespaceParameters + ("marketId" to marketId),
                ) { rows, _ ->
                    val lifecycle = database.sourceLifecycle(codec.progress(rows).lifecycle)
                    if (lifecycle != OrderQueryLifecycle.READY || !rows.getBoolean("settlement_enabled")) {
                        return@query LatestSettledTradeSnapshot(lifecycle, settlementThrough = null, trade = null)
                    }

                    val settlementThrough = rows.getObject("settlement_through", Long::class.javaObjectType) ?: codec.inconsistent()
                    val price = rows.getObject("price", Long::class.javaObjectType)
                    val trade =
                        if (price == null) {
                            null
                        } else {
                            LatestSettledTrade(
                                price = price,
                                quantity = rows.getLong("quantity"),
                                settledAt = rows.getTimestamp("occurred_at").toInstant(),
                            )
                        }
                    LatestSettledTradeSnapshot(lifecycle, settlementThrough, trade)
                }.singleOrNull()
        } catch (error: DataAccessException) {
            throw OrderQueryUnavailableException("latest settled trade database read failed", error)
        }
}
