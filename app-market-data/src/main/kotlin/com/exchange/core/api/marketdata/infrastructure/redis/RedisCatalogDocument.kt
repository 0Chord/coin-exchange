package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.marketdata.application.AppliedMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarket
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.fasterxml.jackson.annotation.JsonInclude

/** 구형 고정 호가 목록과 정책 필드가 유실된 목록을 구분한다. */
internal class RedisCatalogDocument(
    val configurationVersion: String,
    val markets: List<PublicMarket>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val policyMarkets: List<String>? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val policyVersion: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val publicHash: String? = null,
) {
    fun catalog(): PublicMarketCatalog {
        if (policyMarkets != marketsWithPolicy(markets)) throw InvalidMarketCatalogException()
        return try {
            if (policyVersion != null) {
                require(AppliedMarketCatalog.fingerprint(configurationVersion, policyVersion, markets) == publicHash)
            }
            PublicMarketCatalog(configurationVersion, markets, policyVersion, publicHash)
        } catch (_: IllegalArgumentException) {
            throw InvalidMarketCatalogException()
        }
    }

    companion object {
        fun from(catalog: PublicMarketCatalog) =
            RedisCatalogDocument(
                catalog.configurationVersion,
                catalog.markets,
                marketsWithPolicy(catalog.markets),
                catalog.policyVersion,
                catalog.publicHash,
            )

        private fun marketsWithPolicy(markets: List<PublicMarket>): List<String>? =
            markets.mapNotNull { if (it.orderPolicy != null) it.marketId else null }.ifEmpty { null }
    }
}
