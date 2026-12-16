package com.exchange.core.api.config

import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.aeron.feed.LiveQuerySourceSettings
import com.exchange.core.api.trading.infrastructure.aeron.feed.OrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.AeronGatewaySettings
import com.exchange.core.api.trading.infrastructure.aeron.gateway.access.HttpOrderRecoveryGate
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.core.env.Environment

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnProperty(prefix = "exchange.order-query", name = ["consumer-id"])
@ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "live", matchIfMissing = true)
internal class LiveOrderFeedConfig {
    @Bean(destroyMethod = "")
    internal fun liveOrderRecoveryGate(): HttpOrderRecoveryGate = HttpOrderRecoveryGate()

    @Bean(destroyMethod = "close")
    @Lazy(false)
    internal fun orderQueryFeedWorker(
        recoveryGate: HttpOrderRecoveryGate,
        feed: OrderQueryFeedStore,
        namespace: OrderQueryNamespace,
        environment: Environment,
    ): OrderQueryFeedWorker {
        val matchingIngressEntries = environment.getRequiredProperty("exchange.order-query.matching-ingress").split(';')
        val matchingIngressByMarket =
            matchingIngressEntries.associate { entry ->
                require(entry.count { character -> character == '@' } == 1) { "matching query address must be MARKET@ingress" }
                val market = entry.substringBefore('@')
                val ingress = entry.substringAfter('@')
                market to ingress
            }
        require(matchingIngressByMarket.size == matchingIngressEntries.size) { "duplicate query market" }
        val gateway = AeronGatewaySettings.from(boundedGatewayEnvironment(environment))
        return OrderQueryFeedWorker(
            store = feed,
            namespace = namespace,
            consumerId = environment.getRequiredProperty("exchange.order-query.consumer-id"),
            settings = LiveQuerySourceSettings(gateway.runRoot, gateway.ingressEndpoints, gateway.egressEndpoint, gateway.resultTimeoutMs),
            recoveryGate = recoveryGate,
            matchingIngress = matchingIngressByMarket,
        )
    }
}
