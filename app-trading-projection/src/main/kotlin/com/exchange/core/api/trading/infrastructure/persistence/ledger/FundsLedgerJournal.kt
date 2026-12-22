package com.exchange.core.api.trading.infrastructure.persistence.ledger

import com.exchange.core.api.ledger.stream.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.api.trading.infrastructure.persistence.query.LockedArchiveFeed
import com.exchange.core.api.trading.infrastructure.persistence.query.OrderQueryDatabase
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.ledger.reconciliation.LedgerReconciliation
import com.exchange.core.ledger.reconciliation.LedgerReconciliationReport
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.ledger.reconciliation.ReservationHold
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import org.springframework.jdbc.core.PreparedStatementSetter
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.sql.Statement

/** 조회 DB의 원장 순번과 원문을 대조한다. Archive와 Kafka는 같은 namespace 행을 잠근 뒤 기록한다. */
internal class FundsLedgerJournal(
    private val query: OrderQueryDatabase,
    private val jdbc: NamedParameterJdbcTemplate,
    private val mapper: JsonMapper,
) {
    private val parameters = query.namespaceParameters

    fun ledgerThrough(): Long =
        checkNotNull(
            jdbc.queryForObject(
                "select coalesce(max(sequence), 0) from order_query.funds_ledger_batch where namespace = :namespace",
                parameters,
                Long::class.java,
            ),
        )

    fun verifyLedgerPrefix(through: Long) {
        require(through >= 0L)
        if (through == 0L) return
        val found =
            jdbc.queryForObject(
                "select count(*) from order_query.funds_ledger_batch where namespace = :namespace and sequence <= :through",
                parameters + ("through" to through),
                Long::class.java,
            )
        if (found != through) throw ledgerIncomplete("자금 원본에서 회수한 원장 범위에 누락이 있다")
    }

    /** 호출자가 namespace 잠금을 쥔 트랜잭션에서, 이미 커밋된 분개만 제한해 읽는다. */
    fun readLedgerPage(after: Long): List<FundsLedgerBatch> {
        val page = ArrayList<FundsLedgerBatch>(MAX_LEDGER_PAGE_ENTRIES)
        var remainingBytes = FundsLedgerRecovery.MAX_RETAINED_BYTES
        jdbc.jdbcTemplate
            .queryForStream(
                """
                select sequence, log_position, transactions from order_query.funds_ledger_batch
                where namespace = ? and sequence > ? order by sequence limit ?
                """.trimIndent(),
                PreparedStatementSetter { statement ->
                    statement.fetchSize = 1
                    statement.setString(1, parameters.getValue("namespace"))
                    statement.setLong(2, after)
                    statement.setInt(3, MAX_LEDGER_PAGE_ENTRIES)
                },
                RowMapper { row, _ -> decodeStoredLedgerBatch(row) },
            ).use { stream ->
                for (batch in stream.iterator()) {
                    if (batch.canonicalBytes > remainingBytes) break
                    page.add(batch)
                    remainingBytes -= batch.canonicalBytes
                }
            }
        return page
    }

    fun applyLedgerPage(batches: List<FundsLedgerBatch>): Long = applyLedgerPage(batches, archive = false)

    fun applyArchiveLedgerPage(
        batches: List<FundsLedgerBatch>,
        expected: ArchiveWritePosition?,
    ): Long = applyLedgerPage(batches, archive = true, expected = expected)

    private fun applyLedgerPage(
        batches: List<FundsLedgerBatch>,
        archive: Boolean,
        expected: ArchiveWritePosition? = null,
    ): Long {
        require(batches.size in 1..MAX_LEDGER_PAGE_ENTRIES)
        require(batches.sumOf { it.canonicalBytes } <= FundsLedgerRecovery.MAX_RETAINED_BYTES)

        val dataSource = checkNotNull(jdbc.jdbcTemplate.dataSource)
        check(!TransactionSynchronizationManager.hasResource(dataSource)) { "원장 페이지 저장은 독립적으로 커밋해야 한다" }
        validateLedgerPageContents(batches)

        return query.withTransaction {
            val locked = query.lockedProgress()
            val kafkaOwner =
                if (expected == null) {
                    kafkaOwnsLedger()
                } else {
                    require(query.sourceLifecycle(locked.lifecycle) != OrderQueryLifecycle.BLOCKED)
                    LockedArchiveFeed.read(jdbc, query.namespaceKey, locked, expected).kafkaOwnsLedger
                }
            val head = readLedgerHead()
            if (kafkaOwner) {
                if (!archive) throw OrderQueryWriteConflictException("Kafka가 이 원장을 쓰고 있다")
                if (batches.first().sequence - 1L > head.sequence) {
                    throw ledgerIncomplete("확인할 PostgreSQL 원장 순번이 Archive 원장 페이지보다 뒤에 있다")
                }
                val committed = batches.takeWhile { it.sequence <= head.sequence }
                if (committed.isNotEmpty()) verifyStoredLedger(committed)
                return@withTransaction minOf(head.sequence, batches.last().sequence)
            }
            writeLedgerPageWithLock(batches, head)
            batches.last().sequence
        }
    }

    fun kafkaOwnsLedger(): Boolean =
        checkNotNull(
            jdbc.queryForObject(
                "select exists (select 1 from order_query.kafka_funds_ledger_position where namespace = :namespace)",
                parameters,
                Boolean::class.javaObjectType,
            ),
        )

    /** 전환 트랜잭션이 namespace를 잠근 상태에서 Kafka와 비교할 누적 분개 지문을 확인한다. */
    fun verifyLedgerDigestThrough(
        through: Long,
        expectedDigest: String,
    ) {
        var sequence = 0L
        var logPosition = 0L
        var digest = FundsLedgerBatch.GENESIS_DIGEST
        while (sequence < through) {
            val page = readLedgerPage(sequence)
            if (page.isEmpty()) throw ledgerIncomplete("전환에 필요한 원장 묶음 ${sequence + 1} 누락")
            for (batch in page) {
                if (batch.sequence != sequence + 1L) throw ledgerIncomplete("전환에 필요한 원장 묶음 ${sequence + 1} 누락")
                if (!batch.followsLogPosition(logPosition)) throw ledgerMismatch("원장 묶음 ${batch.sequence} 적용 위치가 올바르지 않다")
                digest = batch.digestAfter(digest)
                sequence = batch.sequence
                logPosition = batch.logPosition
            }
        }
        if (digest != expectedDigest) throw ledgerMismatch("Kafka와 PostgreSQL 원장 내용이 다르다")
    }

    fun readLedgerHead(): LedgerHead =
        jdbc
            .query(
                """
                select sequence, log_position from order_query.funds_ledger_batch
                where namespace = :namespace order by sequence desc limit 1
                """.trimIndent(),
                parameters,
            ) { row, _ -> LedgerHead(sequence = row.getLong("sequence"), logPosition = row.getLong("log_position")) }
            .singleOrNull() ?: LedgerHead(sequence = 0L, logPosition = 0L)

    fun validateLedgerPageContents(batches: List<FundsLedgerBatch>) {
        var previousSequence = batches.first().sequence - 1
        var previousPosition = 0L
        for (batch in batches) {
            if (batch.lineage != query.namespace.fundsLineage) throw ledgerMismatch("원장 묶음 ${batch.sequence}의 출처가 다르다")
            if (batch.sequence - 1 != previousSequence) throw ledgerIncomplete("원장 묶음 ${batch.sequence} 앞의 순번이 연속되지 않는다")
            if (!batch.followsLogPosition(previousPosition)) throw ledgerMismatch("원장 묶음 ${batch.sequence}의 적용 위치가 올바르지 않다")
            previousSequence = batch.sequence
            previousPosition = batch.logPosition
        }
    }

    /** 호출자가 namespace를 잠근 트랜잭션에서 분개를 쓰고, 중복을 포함해 저장된 마지막 순번을 반환한다. */
    fun writeLedgerPageWithLock(
        batches: List<FundsLedgerBatch>,
        head: LedgerHead,
    ): Long {
        val overlapCount = batches.indexOfLast { it.sequence <= head.sequence } + 1
        if (overlapCount > 0) verifyStoredLedger(batches.subList(0, overlapCount))
        val firstNew = batches.getOrNull(overlapCount) ?: return head.sequence
        if (firstNew.sequence - 1 != head.sequence) throw ledgerIncomplete("원장 저장 순번 ${firstNew.sequence} 앞에 공백이 있다")
        if (!firstNew.followsLogPosition(head.logPosition)) throw ledgerMismatch("원장 묶음 ${firstNew.sequence}의 적용 위치가 올바르지 않다")

        val rows =
            batches.subList(overlapCount, batches.size).map { batch ->
                parameters +
                    mapOf(
                        "sequence" to batch.sequence,
                        "position" to batch.logPosition,
                        "transactions" to mapper.writeValueAsString(batch.transactions.map(StoredLedgerTransaction::from)),
                    )
            }
        val inserted =
            jdbc.batchUpdate(
                """
                insert into order_query.funds_ledger_batch (namespace, sequence, log_position, transactions)
                values (:namespace, :sequence, :position, cast(:transactions as jsonb))
                """.trimIndent(),
                rows.toTypedArray(),
            )
        check(inserted.size == rows.size && inserted.all { it == 1 || it == Statement.SUCCESS_NO_INFO })
        return batches.last().sequence
    }

    private fun verifyStoredLedger(batches: List<FundsLedgerBatch>) {
        val expected =
            batches.map { batch ->
                mapOf(
                    "sequence" to batch.sequence,
                    "log_position" to batch.logPosition,
                    "transactions" to batch.transactions.map(StoredLedgerTransaction::from),
                )
            }
        jdbc.query(
            """
            select expected.sequence,
                actual.sequence is not null as is_present,
                actual.log_position = expected.log_position and actual.transactions::text = expected.transactions::text as same_batch
            from jsonb_to_recordset(cast(:expected as jsonb)) as expected(sequence bigint, log_position bigint, transactions jsonb)
            left join order_query.funds_ledger_batch actual on actual.namespace = :namespace and actual.sequence = expected.sequence
            order by expected.sequence
            """.trimIndent(),
            parameters + ("expected" to mapper.writeValueAsString(expected)),
            RowCallbackHandler { row ->
                val sequence = row.getLong("sequence")
                if (!row.getBoolean("is_present")) throw ledgerIncomplete("원장 묶음 $sequence 누락")
                if (!row.getBoolean("same_batch")) throw ledgerMismatch("원장 묶음 $sequence 재전송 내용과 저장 내용이 다르다")
            },
        )
    }

    fun reconcileLedger(
        scope: LedgerReconciliationScope,
        logPosition: Long,
        ledger: FundsLedgerProgress,
        balances: List<Balance>,
        reservations: List<ReservationHold>,
        onReadProgress: () -> Unit,
    ): LedgerReconciliationReport =
        query.withTransaction {
            if (!ledger.completeFromGenesis) throw ledgerIncomplete("첫 금융 변경부터 원장이 보존됐는지 확인할 수 없다")
            val source =
                jdbc.jdbcTemplate.queryForStream(
                    """
                    select sequence, log_position, transactions from order_query.funds_ledger_batch
                    where namespace = ? and sequence <= ? order by sequence
                    """.trimIndent(),
                    PreparedStatementSetter { statement ->
                        statement.fetchSize = 128
                        statement.setString(1, parameters.getValue("namespace"))
                        statement.setLong(2, ledger.issued)
                    },
                    RowMapper { row, _ -> decodeStoredLedgerBatch(row) },
                )
            source.use {
                var previousSequence = 0L
                var previousPosition = 0L
                var digest = FundsLedgerBatch.GENESIS_DIGEST
                val transactions =
                    source.iterator().asSequence().flatMap { batch ->
                        if (batch.sequence != Math.addExact(previousSequence, 1L)) {
                            throw ledgerIncomplete("원장 묶음 ${previousSequence + 1} 누락")
                        }
                        if (!batch.followsLogPosition(previousPosition) || batch.logPosition > logPosition) {
                            throw ledgerMismatch("원장 묶음 ${batch.sequence} 적용 위치가 올바르지 않다")
                        }
                        previousSequence = batch.sequence
                        previousPosition = batch.logPosition
                        digest = batch.digestAfter(digest)
                        if (previousSequence % 128 == 0L) onReadProgress()
                        batch.transactions.asSequence()
                    }
                val report = LedgerReconciliation().compare(scope, transactions, balances, reservations)
                if (previousSequence != ledger.issued) throw ledgerIncomplete("자금 위치까지의 원장이 누락됐다")
                if (digest != ledger.digest) throw ledgerMismatch("자금 클러스터와 저장된 원장 내용이 다르다")
                report
            }
        }

    private fun ledgerIncomplete(message: String) = OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, message)

    private fun decodeStoredLedgerBatch(row: ResultSet): FundsLedgerBatch =
        try {
            val payload = mapper.readTree(row.getString("transactions"))
            val stored = mapper.treeToValue(payload, Array<StoredLedgerTransaction>::class.java)

            val canonical = mapper.readTree(mapper.writeValueAsString(stored))
            require(payload == canonical) { "저장된 원장 필드의 타입이 올바르지 않다" }
            FundsLedgerBatch(
                query.namespace.fundsLineage,
                row.getLong("sequence"),
                row.getLong("log_position"),
                stored.map(StoredLedgerTransaction::toTransaction),
            )
        } catch (failure: RuntimeException) {
            throw ledgerMismatch("저장된 분개를 해석할 수 없다", failure)
        }

    private fun ledgerMismatch(
        message: String,
        cause: Throwable? = null,
    ) = OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_MISMATCH, message, cause)
}
