package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.feed.ArchiveWritePosition
import com.exchange.core.api.trading.application.port.MAX_SETTLEMENT_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import com.exchange.core.api.trading.application.port.OrderQueryWriteConflictException
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.ledger.transaction.LedgerPosting
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.trading.protocol.result.SettlementFact
import com.exchange.core.trading.request.TradingIdentifiers
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.sql.Statement
import java.time.OffsetDateTime
import java.time.ZoneOffset

internal class SettlementWriter(
    private val session: OrderFeedSession,
) {
    fun applySettlement(fact: SettlementFact): Long = applySettlementPage(listOf(fact))

    fun applySettlementPage(
        facts: List<SettlementFact>,
        expected: ArchiveWritePosition? = null,
    ): Long {
        require(facts.size in 1..MAX_SETTLEMENT_PAGE_ENTRIES)
        require(facts.sumOf { it.canonicalBytes } <= SettlementFact.MAX_CANONICAL_BYTES)
        val stream = facts.first().stream
        val market = stream.marketId.value
        return session.guarded {
            session.query.withTransaction {
                val current = session.lockedProgress(expected)
                require(session.active.settlementEnabled && current.lifecycle != OrderQueryLifecycle.BLOCKED)
                require(stream == session.active.streams[market]) { "settlement source identity changed" }
                val context = session.active.contexts.getValue(market)
                val storedThrough = current.settlementThrough.getValue(market)
                var writtenThrough = storedThrough
                var previousSequence: Long? = null
                val newSettlements = ArrayList<SettlementWrite>()
                for (fact in facts) {
                    val sequence = fact.resultSequence
                    require(fact.stream == stream) { "settlement page contains different sources" }
                    previousSequence?.let { require(sequence == Math.addExact(it, 1)) { "settlement page has a gap" } }
                    previousSequence = sequence

                    val resultParameters = session.parameters + mapOf("market" to market, "resultSequence" to sequence)
                    val settlements = settlementWrites(fact, context, resultParameters)
                    if (sequence <= storedThrough) {
                        val storedCount =
                            session.jdbc.queryForObject(
                                """
                                select count(*) from order_query.settlement_transaction
                                where namespace = :namespace and market_id = :market and result_sequence = :resultSequence
                                """.trimIndent(),
                                resultParameters,
                                Long::class.java,
                            )
                        if (storedCount != settlements.size.toLong()) {
                            throw OrderQueryWriteConflictException("settlement result $market/$sequence has different fills")
                        }
                        for ((header, postings) in settlements) requireStoredSettlement(header, postings)
                    } else {
                        require(sequence == Math.addExact(writtenThrough, 1)) { "settlement source prefix has a gap" }
                        newSettlements.addAll(settlements)
                        writtenThrough = sequence
                    }
                }
                if (writtenThrough > storedThrough) {
                    insertSettlements(newSettlements)
                    session.jdbc.update(
                        """
                        update order_query.feed_stream set settlement_through = :through
                        where namespace = :namespace and market_id = :market
                        """.trimIndent(),
                        session.parameters + mapOf("market" to market, "through" to writtenThrough),
                    )
                }
                facts.last().resultSequence
            }
        }
    }

    private fun settlementWrites(
        fact: SettlementFact,
        context: TradingMarketContext,
        resultParameters: Map<String, Any>,
    ): List<SettlementWrite> =
        fact.fills.map { fill ->
            val trade = fill.trade
            val transaction = fill.transaction
            val settlementId = TradingIdentifiers.settlement(fact.stream.fundsLineage, context.ordinal, trade.engineSequence)
            require(transaction.ledgerTransactionId == settlementId) { "settlement identity differs from the source" }
            require(transaction.occurredAt.nano % 1_000 == 0) { "settlement timestamp exceeds PostgreSQL precision" }
            val header =
                resultParameters +
                    mapOf(
                        "settlementId" to settlementId,
                        "sourceEventId" to transaction.sourceEventId,
                        "engineSequence" to trade.engineSequence,
                        "makerOrderId" to trade.makerOrderId.value,
                        "takerOrderId" to trade.takerOrderId.value,
                        "makerUserId" to trade.makerUserId.value,
                        "takerUserId" to trade.takerUserId.value,
                        "takerSide" to trade.side.name,
                        "baseAssetId" to context.market.baseAssetId.value,
                        "quoteAssetId" to context.market.quoteAssetId.value,
                        "price" to trade.price.value,
                        "quantity" to trade.quantity.value,
                        "makerFee" to fill.makerFee.value,
                        "takerFee" to fill.takerFee.value,
                        "occurredAt" to OffsetDateTime.ofInstant(transaction.occurredAt, ZoneOffset.UTC),
                    )
            SettlementWrite(header, transaction.postings)
        }

    private data class SettlementWrite(
        val header: Map<String, Any>,
        val postings: List<LedgerPosting>,
    )

    private fun insertSettlements(settlements: List<SettlementWrite>) {
        if (settlements.isEmpty()) return
        val insertedTransactions =
            session.jdbc.batchUpdate(
                """
                insert into order_query.settlement_transaction
                    (namespace, market_id, result_sequence, settlement_id, source_event_id, engine_sequence,
                     maker_order_id, taker_order_id, maker_user_id, taker_user_id, taker_side, base_asset_id,
                     quote_asset_id, price, quantity, maker_fee, taker_fee, occurred_at)
                values (:namespace, :market, :resultSequence, :settlementId, :sourceEventId, :engineSequence,
                        :makerOrderId, :takerOrderId, :makerUserId, :takerUserId, :takerSide, :baseAssetId,
                        :quoteAssetId, :price, :quantity, :makerFee, :takerFee, :occurredAt)
                """.trimIndent(),
                settlements.map { it.header }.toTypedArray(),
            )
        check(insertedTransactions.size == settlements.size && insertedTransactions.all { it == 1 || it == Statement.SUCCESS_NO_INFO })

        val postingRows =
            settlements.flatMap { (header, postings) ->
                val settlementId = header.getValue("settlementId")
                postings.mapIndexed { index, posting ->
                    session.parameters +
                        mapOf(
                            "settlementId" to settlementId,
                            "postingSequence" to index + 1,
                            "accountId" to posting.accountId,
                            "assetId" to posting.assetId.value,
                            "side" to posting.side.name,
                            "amount" to posting.amount.value,
                        )
                }
            }
        val insertedPostings =
            session.jdbc.batchUpdate(
                """
                insert into order_query.settlement_posting (namespace, settlement_id, posting_sequence, account_id, asset_id, side, amount)
                values (:namespace, :settlementId, :postingSequence, :accountId, :assetId, :side, :amount)
                """.trimIndent(),
                postingRows.toTypedArray(),
            )
        check(insertedPostings.size == postingRows.size && insertedPostings.all { it == 1 || it == Statement.SUCCESS_NO_INFO })
    }

    private fun requireStoredSettlement(
        header: Map<String, Any>,
        postings: List<LedgerPosting>,
    ) {
        val sameHeader =
            session.jdbc.queryForObject(
                """
                select exists (
                    select 1 from order_query.settlement_transaction
                    where namespace = :namespace and settlement_id = :settlementId and market_id = :market
                        and result_sequence = :resultSequence and source_event_id = :sourceEventId
                        and engine_sequence = :engineSequence and maker_order_id = :makerOrderId and taker_order_id = :takerOrderId
                        and maker_user_id = :makerUserId and taker_user_id = :takerUserId and taker_side = :takerSide
                        and base_asset_id = :baseAssetId and quote_asset_id = :quoteAssetId and price = :price and quantity = :quantity
                        and maker_fee = :makerFee and taker_fee = :takerFee and occurred_at = :occurredAt
                )
                """.trimIndent(),
                header,
                Boolean::class.java,
            )
        if (sameHeader != true) throw OrderQueryWriteConflictException("settlement ${header["settlementId"]} has different content")
        val storedPostings =
            session.jdbc.query(
                """
                select posting_sequence, account_id, asset_id, side, amount from order_query.settlement_posting
                where namespace = :namespace and settlement_id = :settlementId order by posting_sequence
                """.trimIndent(),
                header,
            ) { row, index ->
                if (row.getInt("posting_sequence") != index + 1) {
                    throw OrderQueryInconsistentException("stored settlement posting positions are not contiguous")
                }
                LedgerPosting(
                    accountId = row.getString("account_id"),
                    assetId = AssetId(row.getString("asset_id")),
                    side = LedgerPostingSide.valueOf(row.getString("side")),
                    amount = Amount(row.getLong("amount")),
                )
            }
        if (postings != storedPostings) {
            throw OrderQueryWriteConflictException("settlement ${header["settlementId"]} has different postings")
        }
    }
}
