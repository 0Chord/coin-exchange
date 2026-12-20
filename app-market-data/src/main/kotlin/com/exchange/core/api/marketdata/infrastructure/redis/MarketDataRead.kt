package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.trading.application.model.OrderQueryCode
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisException
import tools.jackson.core.JacksonException

internal object MarketDataRead {
    fun <R> read(
        status: (OrderQueryCode) -> R,
        read: () -> R,
    ): R =
        try {
            read()
        } catch (error: RedisException) {
            val code =
                if (error is RedisCommandExecutionException && error.message?.startsWith("WRONGTYPE ") == true) {
                    OrderQueryCode.QUERY_INCONSISTENT
                } else {
                    OrderQueryCode.QUERY_UNAVAILABLE
                }
            status(code)
        } catch (_: JacksonException) {
            status(OrderQueryCode.QUERY_INCONSISTENT)
        } catch (_: InvalidMarketCatalogException) {
            status(OrderQueryCode.QUERY_INCONSISTENT)
        }
}
