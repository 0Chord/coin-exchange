package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply

internal class QueryFeedAcknowledgements(
    private val consumerId: String,
    private val sources: QueryFeedSources,
) {
    private val fundsClient = sources.fundsClient

    fun acknowledgeLedger(committedThrough: Long) {
        requireAcknowledged(fundsClient.request(OrderQuerySourceCommand.AckLedger(consumerId, committedThrough)))
    }

    fun acknowledge(
        committedProgress: OrderQueryFeedProgress,
        heads: QueryFeedHeads,
    ) {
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

    private fun requireAcknowledged(reply: OrderQuerySourceReply) {
        if (reply.code == "NOT_READY") throw IllegalStateException("query source is not ready")
        require(reply.code == "ACKNOWLEDGED") { "query source acknowledgement differs" }
    }
}
