package com.exchange.core.api.config

import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryCode
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.PublicMarketDataUseCase
import com.exchange.core.api.trading.application.PublicMarketDataUseCaseImpl
import com.exchange.core.api.trading.infrastructure.persistence.PostgresCandleProjection
import com.exchange.core.api.trading.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.trading.infrastructure.redis.RedisMarketDataCacheWorker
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
        orderQuery: OrderQueryUseCase,
        candleQuery: CandleQueryUseCase,
        redis: ObjectProvider<RedisMarketDataCache>,
        environment: Environment,
    ): PublicMarketDataUseCase {
        val cache = redis.ifAvailable
        if (cache == null) {
            return PublicMarketDataUseCaseImpl(orderQuery::getOrderBook, orderQuery::getLatestSettledTrade, candleQuery::get)
        }
        val historyAvailable = environment.getProperty("exchange.market-data.redis-publisher", Boolean::class.java, false)
        return PublicMarketDataUseCaseImpl(cache::orderBook, cache::latestTrade) { market, interval, count ->
            when {
                count <= RedisMarketDataCache.CANDLE_COUNT -> cache.candles(market, interval, count)
                historyAvailable -> candleQuery.get(market, interval, count)
                else -> RedisMarketDataCache.statusWindow(interval, count, OrderQueryCode.QUERY_NOT_READY)
            }
        }
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = ["exchange.market-data.redis-url"])
    fun redisMarketDataCache(
        namespace: OrderQueryNamespace,
        environment: Environment,
        json: JsonMapper,
    ): RedisMarketDataCache = RedisMarketDataCache(environment.getRequiredProperty("exchange.market-data.redis-url"), namespace, json)

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = ["exchange.market-data.redis-publisher"], havingValue = "true")
    fun redisMarketDataCacheWorker(
        namespace: OrderQueryNamespace,
        cache: RedisMarketDataCache,
        orderQuery: OrderQueryUseCase,
        candleQuery: CandleQueryUseCase,
        projection: PostgresCandleProjection,
    ): RedisMarketDataCacheWorker = RedisMarketDataCacheWorker(namespace.markets, cache, orderQuery, candleQuery, projection)
}
