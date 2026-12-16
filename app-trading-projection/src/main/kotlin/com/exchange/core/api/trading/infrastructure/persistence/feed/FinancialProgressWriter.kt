package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.port.MAX_SETTLEMENT_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.OrderQueryUnavailableException
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.MatchingResultStream

/** 정산된 결과까지만 주문의 금융 완료 순번을 전진시킨다. */
internal class FinancialProgressWriter(
    private val session: OrderFeedSession,
) {
    fun applyFinancial(watermark: MatchingFundsSettledAck): Long =
        session.guarded {
            session.query.withTransaction {
                val current = session.lockedProgress()
                val market = financialMarket(current, watermark)
                require(watermark.through >= 0)
                val applied = current.financialThrough.getValue(market)
                if (watermark.through <= applied) return@withTransaction current.appliedRevision
                val matching = current.matchingThrough.getValue(market)

                val through = if (applied < matching) minOf(watermark.through, Math.addExact(applied, 1)) else watermark.through
                storeFinancial(current.admissionThrough, market, watermark.stream, through)
            }
        }

    fun applyFinancialPage(
        firstSequence: Long,
        watermark: MatchingFundsSettledAck,
        expected: ArchiveWritePosition?,
    ): Long {
        val last = watermark.through
        require(firstSequence > 0 && last >= firstSequence && last - firstSequence < MAX_SETTLEMENT_PAGE_ENTRIES)
        return session.guarded {
            session.query.withTransaction {
                val current = session.lockedProgress(expected)
                val market = financialMarket(current, watermark)
                require(session.active.settlementEnabled)
                val applied = current.financialThrough.getValue(market)
                if (applied >= last) return@withTransaction current.appliedRevision
                if (applied < firstSequence - 1 ||
                    current.matchingThrough.getValue(market) < last || current.settlementThrough.getValue(market) < last
                ) {
                    throw OrderQueryUnavailableException("금융 완료 페이지의 매칭과 정산 저장 위치가 부족합니다")
                }

                var revision = current.appliedRevision
                for (through in applied + 1..last) {
                    revision = storeFinancial(current.admissionThrough, market, watermark.stream, through)
                }
                revision
            }
        }
    }

    private fun financialMarket(
        current: OrderQueryFeedProgress,
        watermark: MatchingFundsSettledAck,
    ): String {
        require(current.lifecycle != OrderQueryLifecycle.BLOCKED)
        val market = watermark.stream.marketId.value
        require(watermark.stream == session.active.streams[market] && watermark.context == session.active.contexts[market]) {
            "financial source identity changed"
        }
        return market
    }

    private fun storeFinancial(
        admissionThrough: Long,
        market: String,
        stream: MatchingResultStream,
        through: Long,
    ): Long {
        val records =
            session.query.recordsAwaitingFinancial(market, through).map { record ->
                require(record.resultStream == stream)
                record.copy(financialThrough = through)
            }
        val revision = session.query.applyNextFeedBatch(admissionThrough, records)
        session.jdbc.update(
            "update order_query.feed_stream set financial_through = :through where namespace = :namespace and market_id = :market",
            session.parameters + mapOf("market" to market, "through" to through),
        )
        return revision
    }
}
