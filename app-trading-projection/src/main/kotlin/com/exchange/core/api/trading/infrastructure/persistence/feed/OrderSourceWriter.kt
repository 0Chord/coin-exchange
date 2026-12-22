package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_BYTES
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.OrderQueryOriginsPendingException
import com.exchange.core.trading.policy.PolicyOrigin
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.protocol.result.MatchingOutcome
import com.exchange.core.trading.protocol.result.MatchingResultEnvelope
import com.exchange.core.trading.request.TradingIdentifiers

/** 접수와 매칭 원문의 중복 여부를 확인한 후 조회 데이터와 처리 위치를 함께 기록한다. */
internal class OrderSourceWriter(
    private val session: OrderFeedSession,
) {
    private val projection = OrderRecordProjection(session.query)
    private val policies = OrderPolicyOrigins(session)

    fun applyAdmission(
        fact: FundsOrderDispatch,
        canonicalPayload: ByteArray,
    ): Long = session.guarded { session.query.withTransaction { writeAdmission(fact, canonicalPayload) } }

    fun applyAdmissionPage(
        facts: List<Pair<FundsOrderDispatch, ByteArray>>,
        expected: ArchiveWritePosition?,
    ) = applySourcePage(facts, expected, ::writeAdmission)

    private fun writeAdmission(
        fact: FundsOrderDispatch,
        canonicalPayload: ByteArray,
        expected: ArchiveWritePosition? = null,
    ): Long =
        applySource(
            expected = expected,
            kind = "ADMISSION",
            key = "funds",
            sequence = fact.admissionSequence,
            payload = canonicalPayload,
            projected = fact.order.marketId.value in session.query.namespace.markets,
        ) { current ->
            require(!fact.isCancellation && fact.admissionSequence == Math.addExact(current.admissionThrough, 1))
            requireOrigin(fact)
            require(policies.codec(fact).admissionBytes(0, fact).contentEquals(canonicalPayload))
            policies.record(fact)
            val records =
                if (fact.order.marketId.value in
                    session.query.namespace.markets
                ) {
                    listOf(projection.admissionRecord(fact))
                } else {
                    emptyList()
                }
            session.query.applyNextFeedBatch(fact.admissionSequence, records)
        }

    fun applyMatching(
        fact: MatchingResultEnvelope,
        canonicalPayload: ByteArray,
    ): Long = session.guarded { session.query.withTransaction { writeMatching(fact, canonicalPayload) } }

    fun applyMatchingPage(
        facts: List<Pair<MatchingResultEnvelope, ByteArray>>,
        expected: ArchiveWritePosition?,
    ) = applySourcePage(facts, expected, ::writeMatching)

    private fun writeMatching(
        fact: MatchingResultEnvelope,
        canonicalPayload: ByteArray,
        expected: ArchiveWritePosition? = null,
    ): Long =
        applySource(
            expected = expected,
            kind = "MATCHING",
            key = fact.stream.marketId.value,
            sequence = fact.resultSequence,
            payload = canonicalPayload,
            projected = fact.stream.marketId.value in session.query.namespace.markets,
        ) { current ->
            val market = fact.stream.marketId.value
            require(fact.stream == session.active.streams[market]) {
                "matching source identity changed"
            }
            require(fact.resultSequence == Math.addExact(current.matchingThrough.getValue(market), 1))
            require(
                fact.effects
                    .map { it.orderId }
                    .distinct()
                    .size == fact.effects.size,
            )
            if (fact.outcome == MatchingOutcome.CANCEL_REJECTED) require(fact.effects.isEmpty())
            val origins = fact.effects.map { it.origin } + fact.input
            origins.forEach { origin ->
                requireOrigin(origin)
                require(origin.order.marketId == fact.stream.marketId)
                if (origin.admissionSequence > current.admissionThrough) throw OrderQueryOriginsPendingException(origin.admissionSequence)
            }
            require(policies.codec(fact.input).resultBytes(0, fact).contentEquals(canonicalPayload))
            policies.requireAdmitted(origins)
            val records =
                if (market in session.query.namespace.markets) {
                    fact.effects.map { effect -> projection.project(effect, fact, current.financialThrough.getValue(market)) }
                } else {
                    emptyList()
                }
            session.query.applyNextFeedBatch(current.admissionThrough, records)
        }

    private fun <T> applySourcePage(
        facts: List<Pair<T, ByteArray>>,
        expected: ArchiveWritePosition?,
        write: (T, ByteArray, ArchiveWritePosition?) -> Long,
    ) {
        require(facts.size in 1..MAX_SOURCE_PAGE_ENTRIES)
        require(facts.sumOf { it.second.size.toLong() } <= MAX_SOURCE_PAGE_BYTES)
        session.guarded {
            session.query.withTransaction {
                var floor = expected
                for ((fact, payload) in facts) {
                    write(fact, payload, floor)
                    floor = null
                }
            }
        }
    }

    private fun applySource(
        expected: ArchiveWritePosition?,
        kind: String,
        key: String,
        sequence: Long,
        payload: ByteArray,
        projected: Boolean,
        apply: (OrderQueryFeedProgress) -> Long,
    ): Long {
        require(payload.isNotEmpty())
        val retainedPayload = payload.copyOf()
        val current = session.lockedProgress(expected)
        val sourceParameters =
            session.parameters + mapOf("kind" to kind, "key" to key, "sequence" to sequence, "payload" to retainedPayload)
        val duplicate =
            session.jdbc
                .query(
                    """
                    select first_revision, canonical_payload = :payload as same_payload from order_query.source_receipt
                    where namespace = :namespace and source_kind = :kind and source_key = :key and source_sequence = :sequence
                    """.trimIndent(),
                    sourceParameters,
                ) { rows, _ -> rows.getLong("first_revision") to rows.getBoolean("same_payload") }
                .singleOrNull()
        if (duplicate != null) {
            val (firstRevision, samePayload) = duplicate
            require(samePayload) { "source receipt has different canonical content" }
            require(firstRevision in 1..current.appliedRevision)
            return firstRevision
        }
        require(current.lifecycle != OrderQueryLifecycle.BLOCKED)
        val revision = apply(current)
        val classification = if (projected) "PROJECTED" else "UNSUPPORTED_QUERY_MARKET"
        session.jdbc.update(
            """
            insert into order_query.source_receipt
                (namespace, source_kind, source_key, source_sequence, canonical_payload, classification, first_revision)
            values (:namespace, :kind, :key, :sequence, :payload, :classification, :revision)
            """.trimIndent(),
            sourceParameters + mapOf("classification" to classification, "revision" to revision),
        )
        if (kind == "ADMISSION") {
            session.jdbc.update(
                "update order_query.feed_consumer set admission_through = :sequence where namespace = :namespace",
                sourceParameters,
            )
        } else {
            session.jdbc.update(
                "update order_query.feed_stream set matching_through = :sequence where namespace = :namespace and market_id = :key",
                sourceParameters,
            )
        }
        return revision
    }

    private fun requireOrigin(origin: FundsOrderDispatch) {
        val market = origin.order.marketId.value
        val stream = session.active.streams[market]
        require(
            stream != null && origin.stream.fundsLineage == stream.fundsLineage &&
                origin.stream.matchingLineage == stream.matchingLineage && origin.stream.marketId == stream.marketId &&
                origin.stream.ownershipEpoch == stream.ownershipEpoch && origin.stream.configurationVersion == stream.configurationVersion,
        )
        require(session.active.contexts[market]?.accepts(origin.context) == true && origin.order.marketId == origin.stream.marketId)
        PolicyOrigin.requireBound(
            origin.context,
            origin.order,
            stream.fundsLineage,
            origin.admissionSequence,
            origin.marketAdmissionSequence,
        )
        require(origin.admissionSequence > 0 && origin.marketAdmissionSequence > 0)
        require(origin.order.orderId == TradingIdentifiers.order(session.query.namespace.fundsLineage, origin.admissionSequence))
    }
}
