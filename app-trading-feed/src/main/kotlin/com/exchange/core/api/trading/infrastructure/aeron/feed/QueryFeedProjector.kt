package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.application.port.OrderQueryOriginsPendingException
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceProgress
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultStream

internal class QueryFeedProjector(
    private val store: OrderQueryFeedStore,
    private val namespace: OrderQueryNamespace,
    private val consumerId: String,
    private val sources: QueryFeedSources,
) {
    private val codec = OrderQuerySourceCodec()
    private val fundsClient = sources.fundsClient
    private val initialFundsDescription = sources.initialFundsDescription

    fun project(heads: QueryFeedHeads): Int {
        var applied = projectAdmissions(heads.admission)
        for ((market, bounds) in heads.matching) {
            applied += projectMatching(market, bounds)
            applied += projectFinancial(market, heads.financial.getValue(market))
            val settlements = heads.settlements[market] ?: continue
            if (heads.verified.settlementThrough.getValue(market) < settlements.issued) {
                applied += projectSettlements(initialFundsDescription.streams.getValue(market), settlements)
            }
        }
        return applied
    }

    private fun projectAdmissions(admissionBounds: OrderQuerySourceProgress): Int {
        var appliedFactCount = 0
        for (attempt in 0 until MAX_FACTS_PER_STREAM) {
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
        for (attempt in 0 until MAX_FACTS_PER_STREAM) {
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
        for (attempt in 0 until MAX_FACTS_PER_STREAM) {
            val progress = store.progress()
            val financialThrough = progress.financialThrough.getValue(market)
            if (financialThrough >= minOf(confirmed, progress.matchingThrough.getValue(market))) break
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

    private fun projectSettlements(
        stream: MatchingResultStream,
        bounds: QueryFactsProgress,
    ): Int {
        val market = stream.marketId.value
        var applied = 0
        repeat(MAX_FACTS_PER_STREAM) {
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
}

private const val MAX_FACTS_PER_STREAM = 32
