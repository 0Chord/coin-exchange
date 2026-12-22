package com.exchange.core.api.trading.infrastructure.persistence.query

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.OrderQueryProgress
import com.exchange.core.api.trading.application.model.order.OrderQueryBatch
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.model.order.OrderQueryRecord
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.atomic.AtomicReference

internal class OrderQueryDatabase(
    val namespace: OrderQueryNamespace,
    private val jdbc: NamedParameterJdbcTemplate,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /** DB에 준비 또는 차단 상태를 저장할 수 없는 동안 같은 WAS의 조회도 차단한다. */
    private val sourceReadGate = AtomicReference<OrderQueryLifecycle?>(null)

    fun suspendSourceReads() {
        sourceReadGate.compareAndSet(null, OrderQueryLifecycle.INITIALIZING)
    }

    fun blockSourceReads() {
        sourceReadGate.set(OrderQueryLifecycle.BLOCKED)
    }

    fun verifySourceReads() {
        sourceReadGate.compareAndSet(OrderQueryLifecycle.INITIALIZING, null)
    }

    fun sourceLifecycle(lifecycle: OrderQueryLifecycle): OrderQueryLifecycle =
        if (lifecycle == OrderQueryLifecycle.BLOCKED) lifecycle else sourceReadGate.get() ?: lifecycle

    val namespaceKey = "${namespace.fundsLineage.high}:${namespace.fundsLineage.low}"
    val namespaceParameters = mapOf("namespace" to namespaceKey)
    val records = OrderRecordCodec(namespace, namespaceKey)

    fun initialize() = initializeRows(verifyMarkets = true)

    fun initializeForMarketActivation() = initializeRows(verifyMarkets = false)

    private fun initializeRows(verifyMarkets: Boolean) {
        write {
            jdbc.update(
                """
                insert into order_query.query_progress
                    (namespace, supported_markets, lifecycle, applied_revision, observed_revision, covered_admission_sequence)
                values (:namespace, cast(:markets as jsonb), 'INITIALIZING', 0, 0, 0)
                on conflict (namespace) do nothing
                """.trimIndent(),
                namespaceParameters + ("markets" to records.marketsPayload),
            )
            if (verifyMarkets) lockedProgress()
        }
    }

    fun lockSupportedMarkets(): Set<String> =
        jdbc
            .queryForObject(
                "select supported_markets::text from order_query.query_progress where namespace = :namespace for update",
                namespaceParameters,
                String::class.java,
            )?.let(records::parseMarkets)
            ?: throw OrderQueryWriteConflictException("order query namespace is not initialized")

    fun addActivatedMarkets() {
        val updated =
            jdbc.update(
                """
                update order_query.query_progress
                set supported_markets = cast(:markets as jsonb), lifecycle = 'INITIALIZING', updated_at = current_timestamp
                where namespace = :namespace and lifecycle <> 'BLOCKED'
                """.trimIndent(),
                namespaceParameters + ("markets" to records.marketsPayload),
            )
        require(updated == 1) { "blocked query namespace cannot change markets" }
    }

    fun observe(observedRevision: Long) {
        write {
            val progress = lockedProgress()
            require(observedRevision >= progress.observedRevision && observedRevision >= progress.appliedRevision)
            if (observedRevision != progress.observedRevision) {
                jdbc.update(
                    """
                    update order_query.query_progress set observed_revision = :observed, updated_at = current_timestamp
                    where namespace = :namespace
                    """.trimIndent(),
                    namespaceParameters + ("observed" to observedRevision),
                )
            }
        }
    }

    fun transitionLifecycle(lifecycle: OrderQueryLifecycle) {
        write {
            val progress = lockedProgress()
            require(progress.lifecycle != OrderQueryLifecycle.BLOCKED || lifecycle != OrderQueryLifecycle.READY)
            if (lifecycle != progress.lifecycle) {
                jdbc.update(
                    """
                    update order_query.query_progress set lifecycle = :lifecycle, updated_at = current_timestamp
                    where namespace = :namespace
                    """.trimIndent(),
                    namespaceParameters + ("lifecycle" to lifecycle.name),
                )
            }
        }
    }

    /** 잠금을 얻은 뒤 재전송을 먼저 확인한다. 재시도 시 최초 적용한 순번을 반환한다. */
    fun apply(batch: OrderQueryBatch): Long =
        write {
            val progress = lockedProgress()
            val payload = records.batchPayload(batch)
            val repeated =
                jdbc
                    .query(
                        """
                        select first_revision, batch_payload = cast(:payload as jsonb) as same_payload
                        from order_query.applied_batch where namespace = :namespace and batch_id = :batchId
                        """.trimIndent(),
                        namespaceParameters + mapOf("batchId" to batch.batchId, "payload" to payload),
                    ) { rows, _ -> rows.getLong("first_revision") to rows.getBoolean("same_payload") }
                    .singleOrNull()
            if (repeated != null) {
                require(repeated.second) { "batch identity already has different content" }
                if (repeated.first !in 1..progress.appliedRevision) records.inconsistent()
                return@write repeated.first
            }
            require(progress.lifecycle != OrderQueryLifecycle.BLOCKED)
            require(batch.expectedRevision == progress.appliedRevision)
            val nextRevision = Math.addExact(progress.appliedRevision, 1)
            require(nextRevision <= progress.observedRevision)
            saveNewBatch(progress, batch, payload, nextRevision)
        }

    /** 수집기는 원본의 재전송을 처리한 뒤 같은 트랜잭션에서 다음 조회 버전을 저장한다. */
    fun applyNextFeedBatch(
        coveredAdmissionSequence: Long,
        records: List<OrderQueryRecord>,
    ): Long =
        write {
            val progress = lockedProgress()
            require(progress.lifecycle != OrderQueryLifecycle.BLOCKED)
            val nextRevision = Math.addExact(progress.appliedRevision, 1)
            val batch =
                OrderQueryBatch(
                    batchId = "feed:revision:$nextRevision",
                    expectedRevision = progress.appliedRevision,
                    coveredAdmissionSequence = coveredAdmissionSequence,
                    records = records,
                )
            saveNewBatch(progress, batch, this.records.batchPayload(batch), nextRevision)
        }

    private fun saveNewBatch(
        progress: OrderQueryProgress,
        batch: OrderQueryBatch,
        payload: String,
        nextRevision: Long,
    ): Long {
        require(batch.coveredAdmissionSequence >= progress.coveredAdmissionSequence)
        batch.records.forEach { record ->
            namespace.requireRecord(record)
            require(record.admissionSequence <= batch.coveredAdmissionSequence)
            findRecord(record.marketId, record.orderId)?.let { previous -> record.requireSuccessorOf(previous) }
            save(record)
        }
        jdbc.update(
            """
            insert into order_query.applied_batch(namespace, batch_id, batch_payload, first_revision)
            values (:namespace, :batchId, cast(:payload as jsonb), :revision)
            """.trimIndent(),
            namespaceParameters + mapOf("batchId" to batch.batchId, "payload" to payload, "revision" to nextRevision),
        )
        check(
            jdbc.update(
                """
                update order_query.query_progress
                set applied_revision = :revision, observed_revision = greatest(observed_revision, :revision),
                    covered_admission_sequence = :covered, updated_at = current_timestamp
                where namespace = :namespace and applied_revision = :expected
                """.trimIndent(),
                namespaceParameters +
                    mapOf(
                        "revision" to nextRevision,
                        "covered" to batch.coveredAdmissionSequence,
                        "expected" to batch.expectedRevision,
                    ),
            ) == 1,
        )
        return nextRevision
    }

    fun lockedProgress(): OrderQueryProgress =
        jdbc
            .query(
                "select * from order_query.query_progress where namespace = :namespace for update",
                namespaceParameters,
            ) { rows, _ -> records.progress(rows) }
            .singleOrNull()
            ?: throw OrderQueryWriteConflictException("order query namespace is not initialized")

    fun findRecord(
        marketId: String,
        orderId: String,
    ): OrderQueryRecord? =
        jdbc
            .query(
                "select * from order_query.order_record where namespace = :namespace and market_id = :marketId and order_id = :orderId",
                namespaceParameters + mapOf("marketId" to marketId, "orderId" to orderId),
            ) { rows, _ -> records.record(rows) }
            .singleOrNull()

    /** 원본 receipt·cursor와 기존 정규화 batch를 같은 공용 JDBC 트랜잭션에 참여시킨다. */
    fun <T> withTransaction(action: () -> T): T = write(action)

    fun <T> executeJdbcTransaction(action: () -> T): T? = transaction.execute { action() }

    fun recordsAwaitingFinancial(
        marketId: String,
        through: Long,
    ): List<OrderQueryRecord> =
        jdbc.query(
            """
            select * from order_query.order_record
            where namespace = :namespace and market_id = :marketId
                and record_payload ->> 'state' <> 'MATCHING_PENDING'
                and cast(record_payload ->> 'financialThrough' as bigint) <
                    cast(record_payload ->> 'lastAffectedResultSequence' as bigint)
                and cast(record_payload ->> 'lastAffectedResultSequence' as bigint) <= :through
            """.trimIndent(),
            namespaceParameters + mapOf("marketId" to marketId, "through" to through),
        ) { rows, _ -> records.record(rows) }

    private fun save(record: OrderQueryRecord) {
        jdbc.update(
            """
            insert into order_query.order_record
                (namespace, market_id, order_id, admission_sequence, market_admission_sequence, record_payload)
            values (:namespace, :marketId, :orderId, :admission, :marketAdmission, cast(:payload as jsonb))
            on conflict (namespace, market_id, order_id)
            do update set record_payload = excluded.record_payload, updated_at = current_timestamp
            """.trimIndent(),
            namespaceParameters +
                mapOf(
                    "marketId" to record.marketId,
                    "orderId" to record.orderId,
                    "admission" to record.admissionSequence,
                    "marketAdmission" to record.marketAdmissionSequence,
                    "payload" to records.encode(record),
                ),
        )
    }

    private fun <T> write(action: () -> T): T =
        try {
            executeJdbcTransaction(action)!!
        } catch (error: OrderQueryWriteConflictException) {
            throw error
        } catch (error: OrderQueryInconsistentException) {
            throw error
        } catch (_: DataIntegrityViolationException) {
            throw OrderQueryWriteConflictException("order query identity conflicts with stored data")
        } catch (_: DataAccessException) {
            throw OrderQueryUnavailableException("order query database write failed")
        } catch (_: IllegalArgumentException) {
            throw OrderQueryWriteConflictException("order query batch violates stored state")
        } catch (_: ArithmeticException) {
            throw OrderQueryWriteConflictException("order query revision exceeds its range")
        }
}
