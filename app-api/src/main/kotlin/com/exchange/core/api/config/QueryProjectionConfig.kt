package com.exchange.core.api.config

import com.exchange.core.api.trading.application.BalanceQueryUseCase
import com.exchange.core.api.trading.application.BalanceQueryUseCaseImpl
import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.CandleQueryUseCaseImpl
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.persistence.CandleProjectionWorker
import com.exchange.core.api.trading.infrastructure.persistence.PostgresBalanceProjection
import com.exchange.core.api.trading.infrastructure.persistence.PostgresCandleProjection
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
internal class QueryProjectionConfig {
    @Bean
    internal fun candleProjection(
        store: PostgresOrderQueryStore,
        jdbc: NamedParameterJdbcTemplate,
    ): PostgresCandleProjection = PostgresCandleProjection(store, jdbc)

    @Bean
    internal fun candleQueryUseCase(projection: PostgresCandleProjection): CandleQueryUseCase = CandleQueryUseCaseImpl(projection)

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["consumer-id"])
    internal fun candleProjectionWorker(
        namespace: OrderQueryNamespace,
        projection: PostgresCandleProjection,
    ): CandleProjectionWorker = CandleProjectionWorker(namespace::markets, projection)

    @Bean
    @ConditionalOnProperty(prefix = "exchange.order-query", name = ["source"], havingValue = "archive")
    internal fun balanceProjection(
        store: PostgresOrderQueryStore,
        ledger: PostgresOrderQueryFeedStore,
        jdbc: NamedParameterJdbcTemplate,
    ): PostgresBalanceProjection = PostgresBalanceProjection(store, ledger, jdbc)

    @Bean
    internal fun balanceQueryUseCase(
        balances: ObjectProvider<PostgresBalanceProjection>,
        archive: ObjectProvider<ArchiveOrderQueryFeedWorker>,
    ): BalanceQueryUseCase =
        BalanceQueryUseCaseImpl({ archive.ifAvailable?.balanceStatus }) { userId, assetId ->
            balances.getObject().read(userId, assetId)
        }
}
