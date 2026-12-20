package com.exchange.core.api.config

import com.exchange.core.api.market.infrastructure.persistence.MarketConfigurationDatabaseSettings
import com.exchange.core.api.market.infrastructure.persistence.PostgresPolicyStore
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.trading.policy.PolicyTopology
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnProperty(name = ["exchange.policy-publication.enabled"], havingValue = "true")
@ConditionalOnProperty(name = ["exchange.policy-admin.enabled"], havingValue = "false", matchIfMissing = true)
class PolicyPublicationStoreConfig {
    @Bean
    fun publicationStore(
        environment: Environment,
        namespace: OrderQueryNamespace,
    ): PostgresPolicyStore {
        val keys = listOf("FUNDING_MARKET_DB_URL", "FUNDING_MARKET_DB_USER", "FUNDING_MARKET_DB_PASSWORD")
        val database = MarketConfigurationDatabaseSettings.from(keys.associateWith { environment.getRequiredProperty(it) })
        val lineage = PolicyTopology.lineage(namespace.fundsLineage)
        val venue = environment.getProperty("exchange.policy-admin.venue", lineage)
        return PostgresPolicyStore(database, venue, lineage)
    }
}
