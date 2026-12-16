package com.exchange.core.api.trading.application

import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.market.CandleInterval
import com.exchange.core.api.trading.application.model.market.CandleQueryResult
import com.exchange.core.api.trading.application.model.market.CandleQueryWindow
import com.exchange.core.api.trading.application.port.CandleQueryReader
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

open class CandleQueryUseCaseImpl(
    private val reader: CandleQueryReader,
) : CandleQueryUseCase {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, propagation = Propagation.REQUIRES_NEW)
    override fun get(
        marketId: String,
        interval: CandleInterval,
        count: Int,
    ): CandleQueryWindow {
        val currentStart = interval.start(Instant.now())
        val to = interval.shift(currentStart, 1)
        val from = interval.shift(to, -count.toLong())
        val result =
            try {
                reader.read(marketId, interval, from, to, count)
            } catch (_: OrderQueryUnavailableException) {
                CandleQueryResult(OrderQueryCode.QUERY_UNAVAILABLE)
            } catch (_: OrderQueryInconsistentException) {
                CandleQueryResult(OrderQueryCode.QUERY_INCONSISTENT)
            }
        return CandleQueryWindow(from, to, result)
    }
}
