package com.exchange.core.api.trading.infrastructure.persistence.query

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.OrderQueryProgress
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.port.ArchivePositionRegressedException
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet

/** namespace 행을 잠근 뒤 같은 트랜잭션에서 읽어야 먼저 커밋한 수집기의 위치가 보인다. */
internal class LockedArchiveFeed private constructor(
    val progress: OrderQueryFeedProgress,
    val kafkaOwnsLedger: Boolean,
    private val position: ArchiveWritePosition,
) {
    fun requireVerifiedPosition(verified: ArchiveWritePosition) {
        if (position != verified) {
            throw OrderQueryUnavailableException("대사 중 조회 DB가 전진해 새 위치에서 다시 검증해야 합니다")
        }
    }

    companion object {
        fun read(
            jdbc: NamedParameterJdbcTemplate,
            namespace: String,
            locked: OrderQueryProgress,
            expected: ArchiveWritePosition,
        ): LockedArchiveFeed {
            require(locked.lifecycle != OrderQueryLifecycle.BLOCKED) { "이미 차단된 조회 DB입니다" }
            val parameters =
                mapOf(
                    "namespace" to namespace,
                    "consumer" to expected.consumerId,
                    "source" to expected.sourceIdentity,
                    "admission" to locked.coveredAdmissionSequence,
                )
            return checkNotNull(
                jdbc.query(
                    """
                    select s.market_id, s.matching_through, s.financial_through, s.settlement_through,
                           (select coalesce(max(sequence), 0) from order_query.funds_ledger_batch
                            where namespace = :namespace) as ledger_through,
                           exists(select 1 from order_query.kafka_funds_ledger_position
                                  where namespace = :namespace) as kafka_owner
                    from order_query.feed_consumer c join order_query.feed_stream s using(namespace)
                    where c.namespace = :namespace and c.consumer_id = :consumer
                      and c.configuration_payload ->> 'sourceIdentity' = :source and c.admission_through = :admission
                    """.trimIndent(),
                    parameters,
                    ResultSetExtractor { rows -> decode(rows, locked, expected) },
                ),
            )
        }

        private fun decode(
            rows: ResultSet,
            locked: OrderQueryProgress,
            expected: ArchiveWritePosition,
        ): LockedArchiveFeed {
            require(rows.next()) { "Archive 조회 소비자 또는 원본 구성이 변경되었습니다" }
            val ledger = rows.getLong("ledger_through")
            val kafkaOwner = rows.getBoolean("kafka_owner")
            val matches = mutableMapOf<String, Long>()
            val settlements = mutableMapOf<String, Long>()
            val financial = mutableMapOf<String, Long>()
            do {
                val market = rows.getString("market_id")
                matches[market] = rows.getLong("matching_through")
                settlements[market] = rows.getLong("settlement_through")
                financial[market] = rows.getLong("financial_through")
            } while (rows.next())
            val progress =
                OrderQueryFeedProgress(
                    expected.consumerId,
                    locked.coveredAdmissionSequence,
                    matches,
                    financial,
                    locked.lifecycle,
                    locked.appliedRevision,
                    settlements,
                )
            val position = ArchiveWritePosition(expected.sourceIdentity, progress, ledger)
            if (position.wentBackFrom(expected)) throw ArchivePositionRegressedException()
            return LockedArchiveFeed(progress, kafkaOwner, position)
        }
    }
}
