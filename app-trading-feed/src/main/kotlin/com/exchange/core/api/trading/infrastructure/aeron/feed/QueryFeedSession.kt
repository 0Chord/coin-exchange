package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.ledger.stream.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.application.model.feed.OrderQuerySourceBounds
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryOriginsPendingException
import com.exchange.core.api.trading.application.port.OrderQueryRecoveryListener
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceProgress
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultStream
import org.slf4j.Logger

/** 한 번 연결한 자금·매칭 원본을 기준으로 DB 진행 위치를 검증하고, 커밋한 순번까지만 확인을 보낸다. */
internal class QueryFeedSession private constructor(
    private val store: OrderQueryFeedStore,
    private val namespace: OrderQueryNamespace,
    private val consumerId: String,
    private val sources: QueryFeedSources,
    private val recoveryGate: OrderQueryRecoveryListener,
    logger: Logger,
) {
    private val recovery = QueryFeedReconciliation(store, consumerId, recoveryGate, logger)
    private val recoveryVerdict get() = recoveryGate.verdict
    private val codec = OrderQuerySourceCodec()
    private val fundsClient = sources.fundsClient
    private val initialFundsDescription = sources.initialFundsDescription
    private val settlementEnabled = initialFundsDescription.capabilityVersion == 2
    private val recoveryMarket = sources.recoveryMarket
    private val recoveryMatchingClient = sources.recoveryMatchingClient
    private var reconciliationTerms: Pair<Long, Long>? = null
    private var retiredLedgerVerified = false

    private fun initializeProjection() {
        store.initialize(
            consumerId = consumerId,
            streams = initialFundsDescription.streams,
            contexts = initialFundsDescription.contexts,
            sourceIdentity = initialFundsDescription.topologySha256,
            settlementEnabled = settlementEnabled,
        )
        if (recoveryMatchingClient != null) {
            store.ledgerThrough()
            beginRecovery()
        } else {
            recoveryGate.publish(
                OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.BLOCKED, OrderQueryRecoveryFailure.SCOPE_UNSUPPORTED),
            )
        }
    }

    fun collect(): Int {
        val heads = verifySources()
        var applied = projectLedger(heads.ledger)
        applied += projectAdmissions(heads.admission)
        for ((market, bounds) in heads.matching) {
            applied += projectMatching(market, bounds)
            applied += projectFinancial(market, heads.financial.getValue(market))
            val settlements = heads.settlements[market] ?: continue
            if (heads.verified.settlementThrough.getValue(market) < settlements.issued) {
                applied += collectSettlements(fundsClient, initialFundsDescription.streams.getValue(market), settlements)
            }
        }
        acknowledge(heads)
        reconcile()
        return applied
    }

    private fun beginRecovery() {
        recoveryGate.publish(OrderQueryRecoveryVerdict(OrderQueryRecoveryStatus.RECOVERING))
    }

    private fun verifySources(): QueryFeedHeads {
        val progressBeforeSourceRead = store.progress()
        val currentFundsDescription = sources.describeFunds()
        val matchingDescriptionByMarket = sources.describeMatching()
        if (recoveryMatchingClient != null) {
            val terms = fundsClient.leadershipTermId to recoveryMatchingClient.leadershipTermId
            if (terms != reconciliationTerms) {
                reconciliationTerms = terms
                retiredLedgerVerified = false
                beginRecovery()
            }
        }
        val admissionBounds = currentFundsDescription.progress.single { it.market == null }
        val matchingBounds =
            matchingDescriptionByMarket.mapValues { (market, description) ->
                description.progress.single { sourceProgress -> sourceProgress.market == market }
            }
        val fundsProgressByMarket =
            currentFundsDescription.progress.filter { it.market != null }.associate { sourceProgress ->
                checkNotNull(sourceProgress.market) to sourceProgress
            }
        val financialThroughByMarket = fundsProgressByMarket.mapValues { (_, progress) -> progress.financialThrough }
        val settlementsByMarket =
            if (settlementEnabled) {
                val settlementCursorsBeforeRead = progressBeforeSourceRead.settlementThrough
                require(fundsProgressByMarket.keys == settlementCursorsBeforeRead.keys)
                fundsProgressByMarket.mapValues { (market, progress) ->
                    val bounds = requireNotNull(progress.settlement) { "settlement progress is missing for $market" }
                    require(bounds.issued == progress.financialThrough && bounds.retiredThrough in 0..bounds.issued)
                    val beforeRead = settlementCursorsBeforeRead.getValue(market)
                    require(beforeRead <= bounds.issued) { "settlement source prefix regressed for $market" }
                    if (bounds.retiredThrough > beforeRead) {
                        val latest = store.progress().settlementThrough.getValue(market)
                        require(bounds.retiredThrough <= latest) { "settlement source prefix is missing for $market" }
                    }
                    bounds
                }
            } else {
                emptyMap()
            }
        val verifiedProgress =
            store.verifySources(
                admission =
                    OrderQuerySourceBounds(
                        issued = admissionBounds.issued,
                        retiredThrough = admissionBounds.retiredThrough,
                        completeFromGenesis = true,
                    ),
                matching =
                    matchingBounds.mapValues { (_, bounds) ->
                        OrderQuerySourceBounds(
                            issued = bounds.issued,
                            retiredThrough = bounds.retiredThrough,
                            completeFromGenesis = true,
                        )
                    },
                financial = financialThroughByMarket,
                expectedBeforeRead = progressBeforeSourceRead,
            )
        if (verifiedProgress.lifecycle == OrderQueryLifecycle.BLOCKED) {
            throw FeedSourceConflict("query checkpoint is blocked")
        }
        return QueryFeedHeads(
            admissionBounds,
            matchingBounds,
            financialThroughByMarket,
            settlementsByMarket,
            verifiedProgress,
            currentFundsDescription.ledgerProgress,
        )
    }

    private fun projectLedger(ledgerBounds: FundsLedgerProgress?): Int {
        var appliedFactCount = 0
        val ledgerFailure = recoveryVerdict.reason
        if (ledgerBounds != null && ledgerFailure != OrderQueryRecoveryFailure.LEDGER_INCOMPLETE &&
            ledgerFailure != OrderQueryRecoveryFailure.LEDGER_MISMATCH &&
            ledgerFailure != OrderQueryRecoveryFailure.SOURCE_PROGRESS_MISMATCH
        ) {
            try {
                if (!retiredLedgerVerified) {
                    store.verifyLedgerPrefix(ledgerBounds.retiredThrough)
                    retiredLedgerVerified = true
                }
                appliedFactCount += collectLedger(fundsClient, ledgerBounds)
            } catch (failure: OrderQueryLedgerException) {
                recovery.blockLedgerRecovery(failure)
            }
        }
        return appliedFactCount
    }

    private fun projectAdmissions(admissionBounds: OrderQuerySourceProgress): Int {
        var appliedFactCount = 0
        for (attempt in 0 until 32) {
            val admissionThrough = store.progress().admissionThrough
            if (admissionThrough >= admissionBounds.issued) break
            val admissionReply =
                fundsClient.request(
                    OrderQuerySourceCommand.Read(consumerId, null, Math.addExact(admissionThrough, 1)),
                )
            val admissionFact = admissionReply.admission
            if (admissionFact == null) {
                if (admissionReply.code == "NOT_READY") throw IllegalStateException("query source is not ready")
                if (admissionReply.code == "PRUNED" && store.progress().admissionThrough > admissionThrough) continue
                throw FeedSourceConflict("admission source returned ${admissionReply.code}")
            }
            require(
                admissionFact.stream.fundsLineage == namespace.fundsLineage &&
                    admissionFact.admissionSequence == admissionThrough + 1,
            )
            val admissionPayload = codec.admissionBytes(0, admissionFact)
            store.applyAdmission(admissionFact, admissionPayload)
            appliedFactCount++
        }
        return appliedFactCount
    }

    private fun projectMatching(
        market: String,
        bounds: OrderQuerySourceProgress,
    ): Int {
        var appliedFactCount = 0
        val matchingClient = sources.matchingClient(market)
        for (attempt in 0 until 32) {
            val matchingThrough = store.progress().matchingThrough.getValue(market)
            if (matchingThrough >= bounds.issued) break
            val matchingReply =
                matchingClient.request(
                    OrderQuerySourceCommand.Read(consumerId, market, Math.addExact(matchingThrough, 1)),
                )
            val matchingFact = matchingReply.result
            if (matchingFact == null) {
                if (matchingReply.code == "NOT_READY") throw IllegalStateException("query source is not ready")
                if (
                    matchingReply.code == "PRUNED" &&
                    store.progress().matchingThrough.getValue(market) > matchingThrough
                ) {
                    continue
                }
                throw FeedSourceConflict("matching source returned ${matchingReply.code}")
            }
            require(
                matchingFact.stream == initialFundsDescription.streams.getValue(market) &&
                    matchingFact.resultSequence == matchingThrough + 1,
            )
            try {
                val matchingPayload = codec.resultBytes(0, matchingFact)
                store.applyMatching(matchingFact, matchingPayload)
                appliedFactCount++
            } catch (
                _: OrderQueryOriginsPendingException,
            ) {
                break
            }
        }
        return appliedFactCount
    }

    private fun projectFinancial(
        market: String,
        confirmed: Long,
    ): Int {
        var appliedFactCount = 0
        for (attempt in 0 until 32) {
            val progress = store.progress()
            val financialThrough = progress.financialThrough.getValue(market)
            if (
                financialThrough >=
                minOf(confirmed, progress.matchingThrough.getValue(market))
            ) {
                break
            }
            store.applyFinancial(
                MatchingFundsSettledAck(
                    stream = initialFundsDescription.streams.getValue(market),
                    through = Math.addExact(financialThrough, 1),
                    context = initialFundsDescription.contexts.getValue(market),
                ),
            )
            appliedFactCount++
        }
        return appliedFactCount
    }

    private fun acknowledge(heads: QueryFeedHeads) {
        val committedProgress = store.progress()
        if (committedProgress.admissionThrough > heads.admission.retiredThrough) {
            val admissionAck =
                fundsClient.request(
                    OrderQuerySourceCommand.Acknowledge(consumerId, null, committedProgress.admissionThrough),
                )
            requireAcknowledged(admissionAck)
        }
        for ((market, matchingThrough) in committedProgress.matchingThrough) {
            val settlementBounds = heads.settlements[market]
            var through = matchingThrough
            if (settlementBounds != null) {
                val acknowledged =
                    minOf(committedProgress.settlementThrough.getValue(market), settlementBounds.issued)
                if (acknowledged > settlementBounds.retiredThrough) {
                    val settlementAck =
                        fundsClient.request(
                            OrderQuerySourceCommand.AcknowledgeSettlements(consumerId, market, acknowledged),
                        )
                    requireAcknowledged(settlementAck)
                }
                through = minOf(matchingThrough, acknowledged)
            }
            if (through <= heads.matching.getValue(market).retiredThrough) continue
            val matchingClient = sources.matchingClient(market)
            val matchingAck =
                matchingClient.request(
                    OrderQuerySourceCommand.Acknowledge(consumerId, market, through),
                )
            requireAcknowledged(matchingAck)
        }
    }

    private fun reconcile() {
        if (recoveryMarket != null && recoveryMatchingClient != null &&
            recoveryVerdict.status == OrderQueryRecoveryStatus.RECOVERING
        ) {
            val stream = initialFundsDescription.streams.getValue(recoveryMarket.marketId.value)
            val scope =
                LedgerReconciliationScope(
                    recoveryMarket.marketId,
                    recoveryMarket.baseAssetId,
                    recoveryMarket.quoteAssetId,
                )
            try {
                recovery.reconcileRecovery(
                    fundsClient,
                    recoveryMatchingClient,
                    initialFundsDescription.topologySha256,
                    stream,
                    scope,
                )
            } catch (failure: OrderQueryLedgerException) {
                recovery.blockLedgerRecovery(failure)
            }
        }
    }

    private fun collectLedger(
        client: OrderQuerySourceClient,
        bounds: FundsLedgerProgress,
    ): Int {
        if (!bounds.completeFromGenesis) {
            throw OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, "초기 분개부터 보존됐는지 확인할 수 없다")
        }
        if (store.ledgerThrough() < bounds.retiredThrough) {
            throw OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_INCOMPLETE, "원본에서 이미 정리한 분개가 DB에 없다")
        }
        if (bounds.retiredThrough == bounds.issued) return 0
        val batches = ArrayList<FundsLedgerBatch>(MAX_LEDGER_PAGE_ENTRIES)
        var readThrough = bounds.retiredThrough
        var remainingBytes = FundsLedgerRecovery.MAX_RETAINED_BYTES
        while (batches.size < MAX_LEDGER_PAGE_ENTRIES && readThrough < bounds.issued) {
            val next = Math.addExact(readThrough, 1L)
            val reply = client.request(OrderQuerySourceCommand.ReadLedger(consumerId, next))
            val batch = reply.ledgerBatch
            if (batch == null) {
                if (reply.code == "PRUNED" && store.ledgerThrough() >= next) {
                    return 0
                }
                if (reply.code == "NOT_READY") throw IllegalStateException("query ledger source is not ready")
                throw OrderQueryLedgerException(
                    OrderQueryRecoveryFailure.LEDGER_INCOMPLETE,
                    "원본에서 분개 묶음 ${next}을 확인할 수 없다 (${reply.code})",
                )
            }
            if (batch.lineage != namespace.fundsLineage || batch.sequence != next) {
                throw OrderQueryLedgerException(OrderQueryRecoveryFailure.LEDGER_MISMATCH, "분개 묶음의 출처나 순번이 다르다")
            }
            if (batch.canonicalBytes > remainingBytes) break
            batches.add(batch)
            remainingBytes -= batch.canonicalBytes
            readThrough = next
        }
        if (batches.isEmpty()) return 0

        val committedThrough = store.applyLedgerPage(batches)
        check(committedThrough == readThrough) { "원장 묶음의 커밋 순번이 다르다" }
        requireAcknowledged(client.request(OrderQuerySourceCommand.AckLedger(consumerId, committedThrough)))
        return batches.size
    }

    private fun collectSettlements(
        fundsClient: OrderQuerySourceClient,
        stream: MatchingResultStream,
        bounds: QueryFactsProgress,
    ): Int {
        val market = stream.marketId.value
        var applied = 0
        repeat(32) {
            val settlementThrough = store.progress().settlementThrough.getValue(market)
            if (settlementThrough >= bounds.issued) return applied
            val next = Math.addExact(settlementThrough, 1L)
            val reply = fundsClient.request(OrderQuerySourceCommand.ReadSettlements(consumerId, market, next))
            val fact = reply.settlement
            if (fact == null) {
                if (reply.code == "NOT_READY") throw IllegalStateException("query source is not ready")
                if (reply.code == "PRUNED" && store.progress().settlementThrough.getValue(market) >= next) return@repeat
                throw FeedSourceConflict("settlement source returned ${reply.code}")
            }
            require(fact.stream == stream && fact.resultSequence == next) { "settlement source result differs" }
            store.applySettlement(fact)
            applied++
        }
        return applied
    }

    private fun requireAcknowledged(reply: OrderQuerySourceReply) {
        if (reply.code == "NOT_READY") throw IllegalStateException("query source is not ready")
        require(reply.code == "ACKNOWLEDGED") { "query source acknowledgement differs" }
    }

    companion object {
        fun open(
            store: OrderQueryFeedStore,
            namespace: OrderQueryNamespace,
            consumerId: String,
            matchingIngress: Map<String, String>,
            fundsIngress: String,
            client: (String) -> OrderQuerySourceClient,
            recoveryGate: OrderQueryRecoveryListener,
            logger: Logger,
        ): QueryFeedSession {
            val sources = QueryFeedSources.connect(namespace, consumerId, fundsIngress, matchingIngress, client)
            val session = QueryFeedSession(store, namespace, consumerId, sources, recoveryGate, logger)
            session.initializeProjection()
            return session
        }
    }
}
