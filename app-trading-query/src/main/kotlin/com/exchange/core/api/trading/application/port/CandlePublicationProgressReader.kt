package com.exchange.core.api.trading.application.port

import com.exchange.core.api.trading.application.model.market.CandlePublicationProgress

fun interface CandlePublicationProgressReader {
    fun publicationProgress(marketId: String): CandlePublicationProgress
}
