package com.exchange.core.api.config

import com.exchange.core.api.marketdata.api.websocket.MarketDataWebSocketHandler
import com.exchange.core.api.marketdata.application.PublicMarketDataUseCase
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
    @Bean(initMethod = "start", destroyMethod = "close")
    fun marketDataWebSocketHandler(
        marketData: PublicMarketDataUseCase,
        json: JsonMapper,
    ): MarketDataWebSocketHandler = MarketDataWebSocketHandler(marketData, json)

    @Bean
    fun marketDataWebSocket(handler: MarketDataWebSocketHandler): WebSocketConfigurer =
        WebSocketConfigurer { registry ->
            registry.addHandler(handler, "/api/trading/v3/market-data/ws")
        }
}
