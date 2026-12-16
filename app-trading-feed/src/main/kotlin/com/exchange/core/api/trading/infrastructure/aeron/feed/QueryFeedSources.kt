package com.exchange.core.api.trading.infrastructure.aeron.feed

import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCommand
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceReply
import com.exchange.core.order.market.MarketDefinition
import com.exchange.core.trading.request.topology.TradingServiceRole

/** 한 연결 세대에서 확인한 구성과 계보를 기준으로 다음 읽기의 원본을 대조한다. */
internal class QueryFeedSources private constructor(
    private val consumerId: String,
    private val matchingIngress: Map<String, String>,
    private val client: (String) -> OrderQuerySourceClient,
    val fundsClient: OrderQuerySourceClient,
    val initialFundsDescription: OrderQuerySourceReply,
    val recoveryMarket: MarketDefinition?,
    val recoveryMatchingClient: OrderQuerySourceClient?,
) {
    fun matchingClient(market: String): OrderQuerySourceClient = client(matchingIngress.getValue(market))

    fun describeFunds(): OrderQuerySourceReply {
        val currentFundsDescription = describeSource(fundsClient, TradingServiceRole.FUNDS, consumerId)
        require(
            currentFundsDescription.streams == initialFundsDescription.streams &&
                currentFundsDescription.contexts == initialFundsDescription.contexts &&
                currentFundsDescription.topologySha256 == initialFundsDescription.topologySha256 &&
                currentFundsDescription.capabilityVersion == initialFundsDescription.capabilityVersion &&
                (currentFundsDescription.ledgerProgress != null) == (recoveryMatchingClient != null),
        )
        return currentFundsDescription
    }

    fun describeMatching(): Map<String, OrderQuerySourceReply> {
        val matchingDescriptionByIngress =
            matchingIngress.values.distinct().associateWith { ingress ->
                describeSource(client(ingress), TradingServiceRole.MATCHING, consumerId)
            }
        return matchingIngress.mapValues { (market, ingress) ->
            val matchingDescription = matchingDescriptionByIngress.getValue(ingress)
            require(
                matchingDescription.topologySha256 == initialFundsDescription.topologySha256 &&
                    matchingDescription.capabilityVersion == initialFundsDescription.capabilityVersion &&
                    matchingDescription.lineage == initialFundsDescription.streams.getValue(market).matchingLineage,
            )
            require(
                matchingDescription.streams[market] == initialFundsDescription.streams.getValue(market) &&
                    matchingDescription.contexts[market] == initialFundsDescription.contexts.getValue(market),
            )
            matchingDescription
        }
    }

    companion object {
        fun connect(
            namespace: OrderQueryNamespace,
            consumerId: String,
            fundsIngress: String,
            matchingIngress: Map<String, String>,
            client: (String) -> OrderQuerySourceClient,
        ): QueryFeedSources {
            val funds = client(fundsIngress)
            val description = describeSource(funds, TradingServiceRole.FUNDS, consumerId)
            val market =
                if (description.ledgerProgress != null) {
                    description.contexts.values
                        .single()
                        .market
                } else {
                    null
                }
            val matching = market?.let { client(matchingIngress.getValue(it.marketId.value)) }
            require(description.lineage == namespace.fundsLineage && description.streams.keys == matchingIngress.keys) {
                "query funds or market assignment differs"
            }
            return QueryFeedSources(consumerId, matchingIngress, client, funds, description, market, matching)
        }

        private fun describeSource(
            client: OrderQuerySourceClient,
            role: TradingServiceRole,
            consumerId: String,
        ): OrderQuerySourceReply {
            val reply = client.request(OrderQuerySourceCommand.Describe)
            if (reply.code == "NOT_READY") throw IllegalStateException("query source is not ready")
            require(
                reply.code == "DESCRIBED" && reply.role == role && reply.consumerId == consumerId,
            ) { "query source capability or owner differs" }
            require(reply.inputContractVersion == 2) { "order query WAS requires source input contract 2" }
            require(reply.capabilityVersion in 1..2) { "unsupported query source capability" }
            return reply
        }
    }
}
