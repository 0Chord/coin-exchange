package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.model.MarketConfigurationSummary

data class MarketConfigurationPageResponse(
    val items: List<MarketConfigurationSummaryResponse>,
    val nextBeforeVersion: Long?,
) {
    companion object {
        /** 커서는 다음 조회의 시작 위치만 안내한다. 마지막 페이지의 행 수도 한도와 같을 수 있다. */
        fun from(
            items: List<MarketConfigurationSummary>,
            limit: Int,
        ): MarketConfigurationPageResponse =
            MarketConfigurationPageResponse(
                items.map(MarketConfigurationSummaryResponse::from),
                items.lastOrNull()?.configVersion?.takeIf { items.size == limit },
            )
    }
}
