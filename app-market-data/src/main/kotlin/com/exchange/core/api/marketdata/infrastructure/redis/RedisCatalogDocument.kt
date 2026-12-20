package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.marketdata.application.AppliedMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarket
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.fasterxml.jackson.annotation.JsonInclude

/** 호가표 전체가 유실되어도 고정 호가 마켓으로 오인하지 않도록 최초 등록본부터 지문을 대조한다. */
internal class RedisCatalogDocument(
    val configurationVersion: String,
    val markets: List<PublicMarket>,
    val publicHash: String,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val policyVersion: String? = null,
) {
    fun catalog(): PublicMarketCatalog {
        if (publicHash != AppliedMarketCatalog.fingerprint(configurationVersion, policyVersion ?: "0", markets)) {
            throw InvalidMarketCatalogException()
        }
        return try {
            PublicMarketCatalog(configurationVersion, markets, policyVersion, publicHash.takeIf { policyVersion != null })
        } catch (_: IllegalArgumentException) {
            throw InvalidMarketCatalogException()
        }
    }

    companion object {
        fun from(catalog: PublicMarketCatalog) =
            RedisCatalogDocument(
                catalog.configurationVersion,
                catalog.markets,
                catalog.publicHash ?: AppliedMarketCatalog.fingerprint(catalog.configurationVersion, "0", catalog.markets),
                catalog.policyVersion,
            )
    }
}
