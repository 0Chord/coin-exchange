package com.exchange.core.api.marketdata.application.port

import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog

/** 자금에서 적용을 확정하고 조회 원본이 준비된 마켓의 목록이다. */
interface PublicMarketCatalogSource {
    val enabled: Boolean get() = true

    fun read(): PublicMarketCatalog?

    fun supportsPrevious(catalog: PublicMarketCatalog): Boolean = false

    fun publishIfCurrent(
        catalog: PublicMarketCatalog,
        publish: () -> Unit,
    )
}
