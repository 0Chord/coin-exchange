package com.exchange.core.api.trading.infrastructure.persistence

import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionPosition
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionRecord
import com.exchange.core.api.ledger.stream.application.model.LedgerIngestionSource
import com.exchange.core.api.ledger.stream.application.port.FundsLedgerIngestionStore
import com.exchange.core.api.ledger.stream.application.port.LedgerIngestionPositionChangedException
import com.exchange.core.api.ledger.stream.application.port.LedgerIngestionStoreUnavailableException
import com.exchange.core.api.ledger.stream.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronizationManager

class PostgresFundsLedgerIngestionStore(
    query: PostgresOrderQueryStore,
    feed: PostgresOrderQueryFeedStore,
    private val jdbc: NamedParameterJdbcTemplate,
) : FundsLedgerIngestionStore {
    private val database = query.database
    private val ledger = feed.ledger

    private val fundsLineage = database.namespace.fundsLineage
    private val namespace = mapOf("namespace" to database.namespaceKey)

    override fun readPosition(): LedgerIngestionPosition? = readPosition(allowUnseeded = false)

    override fun readCutoverPosition(): LedgerIngestionPosition? = readPosition(allowUnseeded = true)

    private fun readPosition(allowUnseeded: Boolean): LedgerIngestionPosition? =
        withLockedTransaction {
            val ledgerThrough = ledger.ledgerThrough()
            val position = readPositionForLedger(ledgerThrough, allowUnseeded)
            ledger.verifyLedgerPrefix(ledgerThrough)
            position
        }

    /** 재개 위치를 확정한 시점부터 같은 잠금을 사용하는 Archive 직접 쓰기가 중단된다. */
    override fun handoff(
        position: LedgerIngestionPosition,
        prefixDigest: String,
    ): LedgerIngestionPosition {
        requireSource(position.source)
        require(position.ledgerThrough > 0 && position.nextOffset > 0)
        return checkNotNull(
            withLockedTransaction {
                if (ledger.kafkaOwnsLedger()) throw LedgerIngestionPositionChangedException()
                val head = ledger.readLedgerHead()
                check(head.sequence == position.ledgerThrough) { "대조 중 PostgreSQL 원장 순번이 변경됐다" }
                ledger.verifyLedgerDigestThrough(head.sequence, prefixDigest)
                writePosition(position)
                position
            },
        )
    }

    override fun appendPage(
        expected: LedgerIngestionPosition?,
        source: LedgerIngestionSource,
        records: List<LedgerIngestionRecord>,
    ): LedgerIngestionPosition {
        requireSource(source)
        require(records.size in 1..MAX_LEDGER_PAGE_ENTRIES)
        var nextOffset = 0L
        for (record in records) {
            require(record.offset in nextOffset until Long.MAX_VALUE) { "Kafka 원장 오프셋이 증가해야 한다: ${record.offset}" }
            nextOffset = record.offset + 1L
        }
        val batches = records.map(LedgerIngestionRecord::batch)
        require(batches.sumOf { it.canonicalBytes } <= FundsLedgerRecovery.MAX_RETAINED_BYTES)
        ledger.validateLedgerPageContents(batches)

        return checkNotNull(
            withLockedTransaction {
                val ledgerHead = ledger.readLedgerHead()
                val current = readPositionForLedger(ledgerHead.sequence)
                if (current != expected) throw LedgerIngestionPositionChangedException()
                require(current == null || current.source == source) { "저장된 Kafka 원장 출처와 일치하지 않는다" }
                val firstOffset = records.first().offset
                val savedOffset = current?.nextOffset ?: 0L
                require(firstOffset >= savedOffset) { "Kafka 오프셋 $firstOffset 이 저장된 다음 위치 $savedOffset 보다 앞선다" }

                val ledgerThrough = ledger.writeLedgerPageWithLock(batches, ledgerHead)
                val advanced = LedgerIngestionPosition(source, nextOffset, ledgerThrough)
                writePosition(advanced)
                advanced
            },
        )
    }

    private fun requireSource(source: LedgerIngestionSource) {
        require(source.clusterId.isNotBlank() && source.topic.isNotBlank() && source.topicId.isNotBlank() && source.partition >= 0)
    }

    private fun readPositionForLedger(
        ledgerThrough: Long,
        allowUnseeded: Boolean = false,
    ): LedgerIngestionPosition? {
        val stored =
            jdbc
                .query(
                    """
                    select funds_lineage_high, funds_lineage_low, kafka_cluster_id, topic_name, topic_id,
                        partition_id, next_offset, ledger_through
                    from order_query.kafka_funds_ledger_position where namespace = :namespace
                    """.trimIndent(),
                    namespace,
                ) { row, _ ->
                    check(row.getLong("funds_lineage_high") == fundsLineage.high && row.getLong("funds_lineage_low") == fundsLineage.low) {
                        "저장된 Kafka 원장 위치의 자금 출처가 다르다"
                    }
                    val source =
                        LedgerIngestionSource(
                            clusterId = row.getString("kafka_cluster_id"),
                            topic = row.getString("topic_name"),
                            topicId = row.getString("topic_id"),
                            partition = row.getInt("partition_id"),
                        )
                    LedgerIngestionPosition(
                        source = source,
                        nextOffset = row.getLong("next_offset"),
                        ledgerThrough = row.getLong("ledger_through"),
                    )
                }.singleOrNull()
        if (stored == null) {
            check(allowUnseeded || ledgerThrough == 0L) { "원장에 $ledgerThrough 순번까지 있지만 저장된 Kafka 재개 위치가 없다" }
            return null
        }
        check(stored.ledgerThrough == ledgerThrough) {
            "저장된 Kafka 원장 순번 ${stored.ledgerThrough}과 실제 마지막 순번 $ledgerThrough 이 일치하지 않는다"
        }
        return stored
    }

    private fun writePosition(position: LedgerIngestionPosition) {
        val source = position.source
        val written =
            jdbc.update(
                """
                insert into order_query.kafka_funds_ledger_position (
                    namespace, funds_lineage_high, funds_lineage_low, kafka_cluster_id, topic_name, topic_id,
                    partition_id, next_offset, ledger_through
                ) values (
                    :namespace, :fundsLineageHigh, :fundsLineageLow, :clusterId, :topic, :topicId,
                    :partition, :nextOffset, :ledgerThrough
                ) on conflict (namespace) do update set
                    next_offset = excluded.next_offset, ledger_through = excluded.ledger_through
                """.trimIndent(),
                namespace +
                    mapOf(
                        "fundsLineageHigh" to fundsLineage.high,
                        "fundsLineageLow" to fundsLineage.low,
                        "clusterId" to source.clusterId,
                        "topic" to source.topic,
                        "topicId" to source.topicId,
                        "partition" to source.partition,
                        "nextOffset" to position.nextOffset,
                        "ledgerThrough" to position.ledgerThrough,
                    ),
            )
        check(written == 1) { "Kafka 원장 위치를 한 건 저장해야 한다" }
    }

    private fun <T> withLockedTransaction(action: () -> T): T? {
        val dataSource = checkNotNull(jdbc.jdbcTemplate.dataSource)
        check(!TransactionSynchronizationManager.hasResource(dataSource)) { "Kafka 원장과 위치는 독립적으로 커밋해야 한다" }
        try {
            return database.executeJdbcTransaction {
                database.lockedProgress()
                action()
            }
        } catch (failure: DataAccessException) {
            throw LedgerIngestionStoreUnavailableException("PostgreSQL이 Kafka 원장 저장 상태를 처리하지 못했다", failure)
        } catch (failure: TransactionException) {
            throw LedgerIngestionStoreUnavailableException("PostgreSQL이 Kafka 원장 트랜잭션을 완료하지 못했다", failure)
        }
    }
}
