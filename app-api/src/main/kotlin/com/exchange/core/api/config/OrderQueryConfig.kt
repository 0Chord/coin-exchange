package com.exchange.core.api.config

import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryUseCaseImpl
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.port.OrderQueryStore
import com.exchange.core.api.trading.infrastructure.aeron.market.AppliedTradingConfigurations
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

/** 주문 접수와 같은 WAS에서 공용 RDB 연결과 마이그레이션을 사용하는 조회 구성이다. */
@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@Import(
    QueryProjectionConfig::class,
    LiveOrderFeedConfig::class,
    ArchiveOrderFeedConfig::class,
    ArchiveMarketDataConfig::class,
)
class OrderQueryConfig {
    @Bean
    fun orderQueryNamespace(environment: Environment): OrderQueryNamespace {
        require(environment.getProperty("exchange.order-query.source", "live") in setOf("live", "archive")) {
            "잘못된 주문 조회 원본 설정입니다"
        }
        return readOrderQueryNamespace(environment)
    }

    @Bean("orderQueryStore")
    internal fun orderQueryStore(
        namespace: OrderQueryNamespace,
        jdbc: NamedParameterJdbcTemplate,
        transactionManager: PlatformTransactionManager,
        archiveNodes: ObjectProvider<OrderQueryArchiveNodes>,
        applied: ObjectProvider<AppliedTradingConfigurations>,
    ): PostgresOrderQueryStore {
        val store = PostgresOrderQueryStore(namespace, jdbc, transactionManager)
        val priorConfiguration =
            archiveNodes.ifAvailable
                ?.funds
                ?.first()
                ?.configuration
                ?.previousConfiguration
        if (priorConfiguration == null && applied.ifAvailable == null) store.initialize()
        store.suspendSourceReads()
        return store
    }

    @Bean("orderQueryUseCase")
    internal fun orderQueryUseCase(
        store: OrderQueryStore,
        orderBooks: ObjectProvider<PublicOrderBooks>,
    ): OrderQueryUseCase =
        OrderQueryUseCaseImpl(store) { market ->
            orderBooks.ifAvailable?.read(market) ?: PublicOrderBookQueryResult(OrderQueryCode.QUERY_NOT_READY)
        }

    @Bean
    fun orderQueryFeedStore(
        store: PostgresOrderQueryStore,
        jdbc: NamedParameterJdbcTemplate,
    ): PostgresOrderQueryFeedStore = PostgresOrderQueryFeedStore(store, jdbc)
}
