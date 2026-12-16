package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryFailure
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryStatus
import com.exchange.core.api.trading.application.model.feed.OrderQueryRecoveryVerdict
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryLedgerException
import com.exchange.core.api.trading.application.port.OrderQueryRecoveryListener
import com.exchange.core.ledger.reconciliation.LedgerReconciliationScope
import org.slf4j.Logger

/** 한 번 연결한 자금·매칭 원본을 기준으로 DB 진행 위치를 검증하고, 커밋한 순번까지만 확인을 보낸다. */
internal class QueryFeedSession private constructor(
    private val store: OrderQueryFeedStore,
    namespace: OrderQueryNamespace,
    private val consumerId: String,
    private val sources: QueryFeedSources,
    private val recoveryGate: OrderQueryRecoveryListener,
    logger: Logger,
) {
    private val recovery = QueryFeedReconciliation(store, consumerId, recoveryGate, logger)
    private val recoveryVerdict get() = recoveryGate.verdict
    private val fundsClient = sources.fundsClient
    private val initialFundsDescription = sources.initialFundsDescription
    private val settlementEnabled = initialFundsDescription.capabilityVersion == 2
    private val recoveryMarket = sources.recoveryMarket
    private val recoveryMatchingClient = sources.recoveryMatchingClient
    private var reconciliationTerms: Pair<Long, Long>? = null
    private val verifier = QueryFeedVerifier(store, settlementEnabled)
    private val acknowledgements = QueryFeedAcknowledgements(consumerId, sources)
    private val ledger = QueryLedgerProjector(store, namespace, consumerId, fundsClient, acknowledgements)
    private val facts = QueryFeedProjector(store, namespace, consumerId, sources)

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
        val ledgerCount = projectLedger(heads)
        val factCount = facts.project(heads)
        acknowledgements.acknowledge(store.progress(), heads)
        reconcile()
        return ledgerCount + factCount
    }

    private fun projectLedger(heads: QueryFeedHeads): Int {
        val verdict = recoveryVerdict
        return try {
            ledger.project(heads.ledger, verdict.reason)
        } catch (failure: OrderQueryLedgerException) {
            recovery.blockLedgerRecovery(failure)
            0
        }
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
                ledger.resetVerification()
                beginRecovery()
            }
        }
        return verifier.verify(progressBeforeSourceRead, currentFundsDescription, matchingDescriptionByMarket)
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
