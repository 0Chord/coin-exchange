package com.exchange.core.api.config

import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.OrderQueryUseCase
import com.exchange.core.api.trading.application.PublicMarketAccess
import com.exchange.core.api.trading.application.PublicMarketCatalogSource
import com.exchange.core.api.trading.application.PublicMarketDataUseCase
import com.exchange.core.api.trading.application.PublicMarketDataUseCaseImpl
import com.exchange.core.api.trading.application.requireOrderQueryText
import com.exchange.core.api.trading.infrastructure.persistence.PostgresCandleProjection
import com.exchange.core.api.trading.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.trading.infrastructure.redis.RedisMarketDataCacheWorker
import com.exchange.core.trading.request.topology.ClusterLineage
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
        namespace: ObjectProvider<OrderQueryNamespace>,
        orderQuery: ObjectProvider<OrderQueryUseCase>,
        candleQuery: ObjectProvider<CandleQueryUseCase>,
        redis: ObjectProvider<RedisMarketDataCache>,
        environment: Environment,
    ): PublicMarketDataUseCase {
        val deliveryOnly = marketDataDeliveryOnly(environment)
        val cache = redis.ifAvailable
        if (cache != null) {
            return PublicMarketDataUseCaseImpl(
                cache::marketAccess,
                cache::orderBook,
                cache::latestTrade,
                cache::candles,
                cache::catalog,
            )
        }

        require(!deliveryOnly) { "공개 시세 전달에는 exchange.market-data.redis-url이 필요합니다" }
        val orders = orderQuery.getObject()
        val candles = candleQuery.getObject()
        val markets = namespace.getObject().markets
        return PublicMarketDataUseCaseImpl(
            { market -> if (market in markets) PublicMarketAccess.ACTIVE else PublicMarketAccess.UNKNOWN },
            orders::getOrderBook,
            { market ->
                require(market in markets) { "unsupported query market" }
                orders.getLatestSettledTrade(market)
            },
            { market, interval, count ->
                require(market in markets) { "unsupported query market" }
                candles.get(market, interval, count)
            },
        )
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = ["exchange.market-data.redis-url"])
    fun redisMarketDataCache(
        namespace: ObjectProvider<OrderQueryNamespace>,
        catalogSource: ObjectProvider<PublicMarketCatalogSource>,
        environment: Environment,
        json: JsonMapper,
    ): RedisMarketDataCache {
        val url = environment.getRequiredProperty("exchange.market-data.redis-url")
        if (marketDataDeliveryOnly(environment)) {
            val markets = environment.getProperty(ORDER_QUERY_MARKETS)?.let(::parseOrderQueryMarkets)
            return RedisMarketDataCache(url, readOrderQueryLineage(environment), json, markets)
        }
        val configured = namespace.getObject()
        val legacyMarkets = configured.markets.takeUnless { catalogSource.ifAvailable?.enabled == true }
        return RedisMarketDataCache(url, configured.fundsLineage, json, legacyMarkets)
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @TradingWasOnly
    @ConditionalOnProperty(name = ["exchange.market-data.redis-publisher"], havingValue = "true")
    fun redisMarketDataCacheWorker(
        namespace: OrderQueryNamespace,
        cache: RedisMarketDataCache,
        orderQuery: OrderQueryUseCase,
        candleQuery: CandleQueryUseCase,
        projection: PostgresCandleProjection,
        catalogSource: ObjectProvider<PublicMarketCatalogSource>,
    ): RedisMarketDataCacheWorker =
        RedisMarketDataCacheWorker(
            namespace.markets,
            cache,
            orderQuery,
            candleQuery,
            projection,
            catalogSource.ifAvailable?.takeIf { it.enabled },
        )
}

private const val ORDER_QUERY_MARKETS = "exchange.order-query.supported-markets"

internal fun readOrderQueryNamespace(environment: Environment): OrderQueryNamespace =
    OrderQueryNamespace(readOrderQueryLineage(environment), parseOrderQueryMarkets(environment.getRequiredProperty(ORDER_QUERY_MARKETS)))

private fun parseOrderQueryMarkets(value: String): Set<String> {
    val markets = value.split(',').map(String::trim)
    require(markets.none(String::isBlank) && markets.distinct().size == markets.size) { "invalid order query markets" }
    markets.forEach(::requireOrderQueryText)
    return markets.toSet()
}

private fun readOrderQueryLineage(environment: Environment): ClusterLineage =
    ClusterLineage(
        environment.getRequiredProperty("exchange.order-query.funds-lineage-high").toLong(),
        environment.getRequiredProperty("exchange.order-query.funds-lineage-low").toLong(),
    )
