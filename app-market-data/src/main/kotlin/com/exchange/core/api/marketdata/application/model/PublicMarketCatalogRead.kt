package com.exchange.core.api.marketdata.application.model

import com.exchange.core.api.trading.application.model.OrderQueryCode

sealed interface PublicMarketCatalogRead {
    data class Ready(
        val catalog: PublicMarketCatalog,
    ) : PublicMarketCatalogRead

    data class Unavailable(
        val code: OrderQueryCode,
    ) : PublicMarketCatalogRead
}
