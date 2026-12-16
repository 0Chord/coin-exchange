package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter
import com.exchange.core.api.trading.infrastructure.aeron.delivery.orders.FundsOrderDeliveryAgent
import com.exchange.core.api.trading.infrastructure.aeron.delivery.results.MatchingResultDeliveryAgent

object SplitServiceInspection {
    fun source(agent: FundsOrderDeliveryAgent) = agent.source

    fun source(agent: MatchingResultDeliveryAgent) = agent.source

    fun matchingLineage(agent: FundsOrderDeliveryAgent) = agent.configuration.matchingLineage

    fun matchingEpoch(agent: FundsOrderDeliveryAgent) = agent.matchingEpoch

    fun inFlightEntries(agent: MatchingResultDeliveryAgent) = agent.inFlightEntries

    fun funds(service: SplitTradingClusterAdapter) = service.node.funds

    fun matching(service: SplitTradingClusterAdapter) = service.node.matching
}
