package com.exchange.core.api.config

import com.exchange.core.api.market.api.MarketConfigurationRequestConverter
import com.exchange.core.api.market.application.MarketConfigurationUseCase
import com.exchange.core.api.market.application.MarketConfigurationUseCaseImpl
import com.exchange.core.api.market.application.model.MarketConfigurationError
import com.exchange.core.api.market.application.model.MarketConfigurationException
import com.exchange.core.api.market.infrastructure.persistence.MarketConfigurationDatabaseSettings
import com.exchange.core.api.market.infrastructure.persistence.PostgresMarketConfigurationStore
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.feed.QueryMarketActivation
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.market.AeronMarketConfigurationActivation
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.transaction.TransactionException

/** 관리 기능은 명시적으로 켠 경우에만 조립한다. */
@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnProperty(name = ["exchange.market-admin.enabled"], havingValue = "true")
class MarketConfigurationAdminConfig {
    @Bean
    internal fun marketConfigurationUseCase(
        environment: Environment,
        archiveNodes: ObjectProvider<OrderQueryArchiveNodes>,
        archiveWorker: ObjectProvider<ArchiveOrderQueryFeedWorker>,
        feedStore: ObjectProvider<PostgresOrderQueryFeedStore>,
    ): MarketConfigurationUseCase {
        val names = listOf("FUNDING_MARKET_DB_URL", "FUNDING_MARKET_DB_USER", "FUNDING_MARKET_DB_PASSWORD")
        val values = names.mapNotNull { name -> environment.getProperty(name)?.let { name to it } }.toMap()
        val store = PostgresMarketConfigurationStore(MarketConfigurationDatabaseSettings.from(values))
        val activation =
            AeronMarketConfigurationActivation(
                nodes = {
                    val selected = archiveNodes.ifAvailable
                    if (selected == null) emptyList() else selected.matching + selected.funds
                },
                verifiedVersion = { archiveWorker.ifAvailable?.verifiedConfigurationVersion },
                verificationFailed = { archiveWorker.ifAvailable?.configurationVerificationFailed == true },
                verifyAssetScales = { configuration -> verifyActivationScales(configuration, feedStore.ifAvailable) },
            )
        return MarketConfigurationUseCaseImpl(store, activation)
    }

    private fun verifyActivationScales(
        configuration: SplitTradingConfiguration,
        store: PostgresOrderQueryFeedStore?,
    ) {
        val prior = checkNotNull(configuration.previousConfiguration)
        val activation = checkNotNull(QueryMarketActivation.from(configuration))
        val manifest = configuration.topology.fundsManifest
        try {
            if (store == null) throw OrderQueryUnavailableException("order query store is not configured")
            store.verifyActivationAssetScales(
                setOf(prior.topologySha256, configuration.topologySha256),
                activation.requiredPreviousAssetScales,
                activation.assetScales,
            )
        } catch (failure: RuntimeException) {
            val error =
                when (failure) {
                    is OrderQueryInconsistentException, is OrderQueryWriteConflictException -> MarketConfigurationError.CONTENT_CONFLICT
                    is OrderQueryUnavailableException, is TransactionException -> MarketConfigurationError.RESULT_UNCONFIRMED
                    else -> throw failure
                }
            throw MarketConfigurationException(error, "activation-asset-scales", manifest.configurationVersion)
        }
    }

    @Bean
    fun marketConfigurationRequestConverter(): MarketConfigurationRequestConverter = MarketConfigurationRequestConverter()
}
