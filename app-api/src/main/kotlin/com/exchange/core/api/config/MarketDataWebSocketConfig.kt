package com.exchange.core.api.config

import com.exchange.core.api.trading.api.MarketDataWebSocketHandler
import com.exchange.core.api.trading.application.CandleQueryUseCase
import com.exchange.core.api.trading.application.OrderQueryNamespace
import com.exchange.core.api.trading.application.OrderQueryUseCase
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.socket.config.annotation.EnableWebSocket
import org.springframework.web.socket.config.annotation.WebSocketConfigurer
import tools.jackson.databind.json.JsonMapper

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSocket
internal class MarketDataWebSocketConfig {
    @Bean(destroyMethod = "close")
    fun marketDataWebSocketHandler(
        namespace: OrderQueryNamespace,
        orderQuery: OrderQueryUseCase,
        candles: CandleQueryUseCase,
        json: JsonMapper,
    ): MarketDataWebSocketHandler = MarketDataWebSocketHandler(namespace.markets, orderQuery::getOrderBook, candles::get, json)

    @Bean
    fun marketDataWebSocket(handler: MarketDataWebSocketHandler): WebSocketConfigurer =
        WebSocketConfigurer { registry ->
            registry.addHandler(handler, "/api/trading/v3/market-data/ws")
        }
}
