package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.api.trading.infrastructure.persistence.query.LockedArchiveFeed
import com.exchange.core.api.trading.infrastructure.persistence.query.OrderQueryDatabase
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/** 원문과 조회 진행 위치를 한 트랜잭션에서 갱신하며, 원본 충돌은 해당 트랜잭션 밖에서 차단 상태로 남긴다. */
internal class OrderFeedSession(
    val query: OrderQueryDatabase,
    val jdbc: NamedParameterJdbcTemplate,
) {
    val parameters = query.namespaceParameters

    @Volatile
    var subscription: FeedSubscription? = null
        private set

    val active: FeedSubscription
        get() = checkNotNull(subscription) { "query source consumer is not initialized" }

    fun activate(subscription: FeedSubscription) {
        this.subscription = subscription
    }

    fun progress(): OrderQueryFeedProgress = guarded { query.withTransaction { lockedProgress() } }

    fun verifySources(
        admission: OrderQuerySourceBounds,
        matching: Map<String, OrderQuerySourceBounds>,
        financial: Map<String, Long>,
        expectedBeforeRead: OrderQueryFeedProgress?,
        expected: ArchiveWritePosition?,
    ): OrderQueryFeedProgress =
        guarded {
            val verifiedProgress =
                query.withTransaction {
                    val current = lockedProgress(expected, verifying = true)
                    if (current.lifecycle == OrderQueryLifecycle.BLOCKED) return@withTransaction current
                    require(matching.keys == active.streams.keys) { "source market assignment changed" }
                    require(financial.isEmpty() || financial.keys == active.streams.keys) { "financial source market assignment changed" }
                    val beforeRead = expectedBeforeRead ?: current
                    require(beforeRead.consumerId == current.consumerId && beforeRead.appliedRevision <= current.appliedRevision)
                    require(beforeRead.admissionThrough <= current.admissionThrough)
                    require(
                        beforeRead.matchingThrough.keys == active.streams.keys && beforeRead.financialThrough.keys == active.streams.keys,
                    )
                    active.streams.keys.forEach { market ->
                        require(beforeRead.matchingThrough.getValue(market) <= current.matchingThrough.getValue(market))
                        require(beforeRead.financialThrough.getValue(market) <= current.financialThrough.getValue(market))
                    }
                    val consumer = consumer()
                    if (!consumer.sourcesVerified) {
                        require(admission.completeFromGenesis && matching.values.all { it.completeFromGenesis }) {
                            "source history has no proven bootstrap"
                        }
                    }
                    requireBounds(admission, current.admissionThrough, beforeRead.admissionThrough)
                    matching.forEach { (market, bounds) ->
                        requireBounds(bounds, current.matchingThrough.getValue(market), beforeRead.matchingThrough.getValue(market))
                    }

                    var backlog = maxOf(0L, Math.subtractExact(admission.issued, current.admissionThrough))
                    matching.forEach { (market, bounds) ->
                        val pending = maxOf(0L, Math.subtractExact(bounds.issued, current.matchingThrough.getValue(market)))
                        backlog = Math.addExact(backlog, pending)
                    }
                    financial.forEach { (market, through) ->
                        val applied = current.financialThrough.getValue(market)
                        require(through >= beforeRead.financialThrough.getValue(market)) { "financial source prefix regressed" }
                        val head = minOf(through, matching.getValue(market).issued)
                        backlog = Math.addExact(backlog, maxOf(0L, Math.subtractExact(head, applied)))
                    }
                    val ready = consumer.bootstrapComplete || backlog == 0L
                    jdbc.update(
                        """
                        update order_query.feed_consumer set initial_sources_verified = true, bootstrap_complete = :ready
                        where namespace = :namespace
                        """.trimIndent(),
                        parameters + ("ready" to ready),
                    )
                    val progress = query.lockedProgress()
                    query.observe(maxOf(progress.observedRevision, Math.addExact(progress.appliedRevision, backlog)))
                    query.transitionLifecycle(if (ready) OrderQueryLifecycle.READY else OrderQueryLifecycle.INITIALIZING)
                    lockedProgress()
                }
            if (verifiedProgress.lifecycle == OrderQueryLifecycle.BLOCKED) query.blockSourceReads() else query.verifySourceReads()
            verifiedProgress
        }

    fun suspendProjection() {
        query.suspendSourceReads()
        query.withTransaction {
            if (query.lockedProgress().lifecycle != OrderQueryLifecycle.BLOCKED) {
                query.transitionLifecycle(OrderQueryLifecycle.INITIALIZING)
            }
        }
    }

    fun block(reason: String) {
        query.blockSourceReads()
        query.withTransaction {
            query.lockedProgress()
            query.transitionLifecycle(OrderQueryLifecycle.BLOCKED)
            jdbc.update(
                "update order_query.feed_consumer set blocked_reason = :reason where namespace = :namespace and blocked_reason is null",
                parameters + ("reason" to reason.take(256)),
            )
        }
    }

    fun lockedProgress(
        expected: ArchiveWritePosition? = null,
        verifying: Boolean = false,
    ): OrderQueryFeedProgress {
        val active = active
        val progress = query.lockedProgress()
        if (expected != null) {
            require(active.consumerId == expected.consumerId && active.streams.keys == expected.matches.keys && active.settlementEnabled)
            require(query.sourceLifecycle(progress.lifecycle) != OrderQueryLifecycle.BLOCKED)
            val feed = LockedArchiveFeed.read(jdbc, query.namespaceKey, progress, expected)
            if (verifying) feed.requireVerifiedPosition(expected)
            return feed.progress
        }
        val consumer = consumer()
        require(consumer.id == active.consumerId) { "query consumer identity changed" }
        val streamCursors =
            jdbc.query(
                """
                select market_id, matching_through, financial_through, settlement_through
                from order_query.feed_stream where namespace = :namespace
                """.trimIndent(),
                parameters,
            ) { row, _ ->
                StreamCursor(
                    market = row.getString("market_id"),
                    matching = row.getLong("matching_through"),
                    financial = row.getLong("financial_through"),
                    settlement = row.getLong("settlement_through"),
                )
            }
        require(streamCursors.map { it.market }.toSet() == active.streams.keys)
        require(consumer.admission == progress.coveredAdmissionSequence)
        return OrderQueryFeedProgress(
            consumerId = active.consumerId,
            admissionThrough = consumer.admission,
            matchingThrough = streamCursors.associate { it.market to it.matching },
            financialThrough = streamCursors.associate { it.market to it.financial },
            lifecycle = progress.lifecycle,
            appliedRevision = progress.appliedRevision,
            settlementThrough = if (active.settlementEnabled) streamCursors.associate { it.market to it.settlement } else emptyMap(),
        )
    }

    private fun consumer(): Consumer =
        jdbc
            .query(
                "select * from order_query.feed_consumer where namespace = :namespace",
                parameters,
            ) { row, _ ->
                Consumer(
                    id = row.getString("consumer_id"),
                    admission = row.getLong("admission_through"),
                    sourcesVerified = row.getBoolean("initial_sources_verified"),
                    bootstrapComplete = row.getBoolean("bootstrap_complete"),
                )
            }.singleOrNull() ?: throw OrderQueryInconsistentException("stored source consumer is missing")

    private fun requireBounds(
        bounds: OrderQuerySourceBounds,
        cursor: Long,
        beforeRead: Long,
    ) {
        require(bounds.retiredThrough <= cursor && beforeRead <= bounds.issued) { "source prefix is missing or regressed" }
    }

    fun <T> guarded(action: () -> T): T =
        try {
            action()
        } catch (failure: OrderQueryWriteConflictException) {
            persistBlockOrSuppress(failure, "source content or identity conflict")
            throw failure
        } catch (failure: OrderQueryInconsistentException) {
            persistBlockOrSuppress(failure, "stored source state is inconsistent")
            throw failure
        }

    private fun persistBlockOrSuppress(
        failure: Exception,
        reason: String,
    ) {
        try {
            block(reason)
        } catch (unavailable: Exception) {
            failure.addSuppressed(unavailable)
        }
    }

    private data class Consumer(
        val id: String,
        val admission: Long,
        val sourcesVerified: Boolean,
        val bootstrapComplete: Boolean,
    )

    private data class StreamCursor(
        val market: String,
        val matching: Long,
        val financial: Long,
        val settlement: Long,
    )
}
