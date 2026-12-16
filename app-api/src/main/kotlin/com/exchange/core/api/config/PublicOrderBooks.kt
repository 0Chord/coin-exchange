package com.exchange.core.api.config

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.PublicOrderBookQueryResult
import com.exchange.core.api.trading.infrastructure.aeron.feed.PublicOrderBookWorker

internal class PublicOrderBooks(
    private val workers: List<PublicOrderBookWorker>,
) : AutoCloseable {
    private val byMarket = workers.flatMap { worker -> worker.markets.map { market -> market to worker } }.toMap()

    fun start() = workers.forEach { it.start() }

    fun read(market: String): PublicOrderBookQueryResult =
        byMarket[market]?.read(market) ?: PublicOrderBookQueryResult(OrderQueryCode.QUERY_NOT_READY)

    override fun close() {
        var failure: RuntimeException? = null
        for (worker in workers) {
            try {
                worker.close()
            } catch (error: RuntimeException) {
                val prior = failure
                if (prior == null) failure = error else prior.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}
