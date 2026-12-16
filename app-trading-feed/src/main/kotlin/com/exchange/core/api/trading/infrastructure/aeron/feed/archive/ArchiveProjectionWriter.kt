package com.exchange.core.api.trading.infrastructure.aeron.feed.archive

import com.exchange.core.api.ledger.stream.application.port.MAX_LEDGER_PAGE_ENTRIES
import com.exchange.core.api.trading.application.model.feed.OrderQueryFeedProgress
import com.exchange.core.api.trading.application.port.MAX_SETTLEMENT_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_BYTES
import com.exchange.core.api.trading.application.port.MAX_SOURCE_PAGE_ENTRIES
import com.exchange.core.api.trading.application.port.OrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.feed.MarketProjectionHead
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery
import com.exchange.core.trading.protocol.result.MatchingFundsSettledAck
import com.exchange.core.trading.protocol.result.SettlementFact

/** 접수, 원장, 매칭, 정산의 저장 순번은 DB 반영이 끝난 뒤에만 전진한다. */
internal class ArchiveProjectionWriter(
    private val store: OrderQueryFeedStore,
    private val projection: ArchiveProjectionCursor,
    private val checkRunning: () -> Unit,
    configuration: SplitTradingConfiguration,
) {
    private val codec = OrderQuerySourceCodec(configuration.inputContractVersion)
    private val emptyPositions = projection.contexts.keys.associateWith { 0L }
    var saved = StoredProjectionPositions(0L, emptyPositions, emptyPositions, emptyPositions, 0L)

    fun writeFunding() {
        writeAdmissions()
        writeLedger()
    }

    private fun writeAdmissions() {
        while (projection.admissions.isNotEmpty()) {
            checkRunning()
            val page = sourcePage(projection.admissions, encode = { codec.admissionBytes(0, it) })
            if (page.size == 1) {
                val (fact, payload) = page.single()
                store.applyAdmission(fact, payload)
            } else {
                store.applyAdmissionPage(page)
            }
            saved = saved.copy(admissions = maxOf(saved.admissions, page.last().first.admissionSequence))
            repeat(page.size) { projection.admissions.removeFirst() }
        }
    }

    private fun writeLedger() {
        while (projection.ledger.isNotEmpty()) {
            checkRunning()
            val page = ArrayList<FundsLedgerBatch>(MAX_LEDGER_PAGE_ENTRIES)
            var remainingBytes = FundsLedgerRecovery.MAX_RETAINED_BYTES
            for (batch in projection.ledger) {
                if (page.size == MAX_LEDGER_PAGE_ENTRIES || batch.canonicalBytes > remainingBytes) break
                page.add(batch)
                remainingBytes -= batch.canonicalBytes
            }
            require(page.isNotEmpty()) { "Archive 원장 분개가 DB 쓰기 한도를 초과했습니다" }
            val through = store.applyArchiveLedgerPage(page)
            saved = saved.copy(ledger = maxOf(saved.ledger, through))
            while (projection.ledger.isNotEmpty() && projection.ledger.first().sequence <= through) projection.ledger.removeFirst()
            projection.waitingForKafkaLedger = through < page.last().sequence
            if (projection.waitingForKafkaLedger) break
        }
    }

    fun writeMatchingAndSettlements() {
        for ((market, head) in projection.matchingHeads) {
            projectMatching(market, head)
            projectSettlements(market, head)
        }
    }

    private fun projectMatching(
        market: String,
        head: MarketProjectionHead,
    ) {
        while (head.results.isNotEmpty()) {
            checkRunning()
            val page =
                sourcePage(head.results, encode = { codec.resultBytes(0, it) }) { fact ->
                    fact.input.admissionSequence <= saved.admissions &&
                        fact.effects.all { it.origin.admissionSequence <= saved.admissions }
                }
            if (page.isEmpty()) break
            if (page.size == 1) {
                val (fact, payload) = page.single()
                store.applyMatching(fact, payload)
            } else {
                store.applyMatchingPage(page)
            }
            val through = maxOf(saved.matches.getValue(market), page.last().first.resultSequence)
            saved = saved.copy(matches = saved.matches + (market to through))
            repeat(page.size) { head.results.removeFirst() }
        }
    }

    private fun projectSettlements(
        market: String,
        head: MarketProjectionHead,
    ) {
        val confirmedLedgerThrough =
            projection.ledger
                .firstOrNull()
                ?.sequence
                ?.minus(1) ?: projection.ledgerThrough
        while (head.settlements.isNotEmpty()) {
            val page = ArrayList<SettlementFact>(MAX_SETTLEMENT_PAGE_ENTRIES)
            var remainingBytes = SettlementFact.MAX_CANONICAL_BYTES
            for (pending in head.settlements) {
                val fact = pending.fact
                if (fact.resultSequence > saved.matches.getValue(market) || pending.ledgerThrough > confirmedLedgerThrough ||
                    page.size == MAX_SETTLEMENT_PAGE_ENTRIES || fact.canonicalBytes > remainingBytes
                ) {
                    break
                }
                page.add(fact)
                remainingBytes -= fact.canonicalBytes
            }
            if (page.isEmpty()) break

            checkRunning()
            val last = page.last().resultSequence
            val stored = if (page.size == 1) store.applySettlement(page.first()) else store.applySettlementPage(page)
            check(stored == last)
            saved = saved.copy(settlements = saved.settlements + (market to maxOf(saved.settlements.getValue(market), stored)))

            checkRunning()
            val watermark = MatchingFundsSettledAck(projection.streams.getValue(market), last, projection.contexts.getValue(market))
            if (page.size == 1) store.applyFinancial(watermark) else store.applyFinancialPage(page.first().resultSequence, watermark)
            saved = saved.copy(financial = saved.financial + (market to maxOf(saved.financial.getValue(market), last)))
            repeat(page.size) { head.settlements.removeFirst() }
        }
    }

    private fun <T> sourcePage(
        facts: ArrayDeque<T>,
        encode: (T) -> ByteArray,
        canApply: (T) -> Boolean = { true },
    ): List<Pair<T, ByteArray>> {
        val page = ArrayList<Pair<T, ByteArray>>(MAX_SOURCE_PAGE_ENTRIES)
        var remainingBytes = MAX_SOURCE_PAGE_BYTES
        for (fact in facts) {
            if (page.size == MAX_SOURCE_PAGE_ENTRIES || !canApply(fact)) break
            val payload = encode(fact)
            if (page.isNotEmpty() && payload.size > remainingBytes) break
            page.add(fact to payload)
            remainingBytes -= payload.size
        }
        return page
    }

    fun savedSequences(progress: OrderQueryFeedProgress): StoredProjectionPositions {
        checkRunning()
        return StoredProjectionPositions(
            progress.admissionThrough,
            progress.matchingThrough,
            progress.settlementThrough,
            progress.financialThrough,
            store.ledgerThrough(),
        )
    }
}
