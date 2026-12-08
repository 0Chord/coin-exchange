package com.exchange.core.api.config

import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.PublicMarketDataUseCase
import com.exchange.core.api.trading.application.PublicMarketDataUseCaseImpl
import com.exchange.core.api.trading.infrastructure.persistence.PostgresCandleProjection
import com.exchange.core.api.trading.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.trading.infrastructure.redis.RedisMarketDataCacheWorker
import com.exchange.core.trading.ClusterLineage
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import tools.jackson.databind.json.JsonMapper

@Configuration(proxyBeanMethods = false)
internal class MarketDataQueryConfig {
    @Bean
    fun publicMarketDataUseCase(
        namespace: OrderQueryNamespace,
        orderQuery: ObjectProvider<OrderQueryUseCase>,
        candleQuery: ObjectProvider<CandleQueryUseCase>,
        redis: ObjectProvider<RedisMarketDataCache>,
        environment: Environment,
    ): PublicMarketDataUseCase {
        val cache = redis.ifAvailable
        if (cache != null) return PublicMarketDataUseCaseImpl(namespace, cache::orderBook, cache::latestTrade, cache::candles)

        require(!marketDataDeliveryOnly(environment)) { "공개 시세 전달에는 exchange.market-data.redis-url이 필요합니다" }
        val orders = orderQuery.getObject()
        val candles = candleQuery.getObject()
        return PublicMarketDataUseCaseImpl(namespace, orders::getOrderBook, orders::getLatestSettledTrade, candles::get)
    }

    @Bean
    @ConditionalOnProperty(name = [MARKET_DATA_DELIVERY_ONLY], havingValue = "true")
    fun deliveryOrderQueryNamespace(environment: Environment): OrderQueryNamespace = readOrderQueryNamespace(environment)

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = ["exchange.market-data.redis-url"])
    fun redisMarketDataCache(
        namespace: OrderQueryNamespace,
        environment: Environment,
        json: JsonMapper,
    ): RedisMarketDataCache = RedisMarketDataCache(environment.getRequiredProperty("exchange.market-data.redis-url"), namespace, json)

    @Bean(initMethod = "start", destroyMethod = "close")
    @TradingWasOnly
    @ConditionalOnProperty(name = ["exchange.market-data.redis-publisher"], havingValue = "true")
    fun redisMarketDataCacheWorker(
        namespace: OrderQueryNamespace,
        cache: RedisMarketDataCache,
        orderQuery: OrderQueryUseCase,
        candleQuery: CandleQueryUseCase,
        projection: PostgresCandleProjection,
    ): RedisMarketDataCacheWorker = RedisMarketDataCacheWorker(namespace.markets, cache, orderQuery, candleQuery, projection)
}

internal fun readOrderQueryNamespace(environment: Environment): OrderQueryNamespace {
    val prefix = "exchange.order-query."
    val markets = environment.getRequiredProperty(prefix + "supported-markets").split(',').map(String::trim)
    require(markets.none(String::isBlank) && markets.distinct().size == markets.size) { "invalid order query markets" }
    return OrderQueryNamespace(
        ClusterLineage(
            environment.getRequiredProperty(prefix + "funds-lineage-high").toLong(),
            environment.getRequiredProperty(prefix + "funds-lineage-low").toLong(),
        ),
        markets.toSet(),
    )
}
