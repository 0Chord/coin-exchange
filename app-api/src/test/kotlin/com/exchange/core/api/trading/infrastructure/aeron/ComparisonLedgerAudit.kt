package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.archive.AeronSplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveMember
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings
import com.exchange.core.ledger.transaction.LedgerPostingSide
import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.ledger.transaction.LedgerTransactionType
import com.exchange.core.trading.funding.ledger.FundsLedgerBatch
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.util.EnumMap

/** 측정과 잔고 캡처를 끝낸 뒤 자금 리더의 확정 로그에서 GTC 분개를 재구성한다. */
internal class ComparisonLedgerAudit {
    private val counts = EnumMap<LedgerTransactionType, Long>(LedgerTransactionType::class.java)
    private val amounts = mutableMapOf<String, Long>()
    private var sequence = 0L
    private var position = 0L
    private var digest = FundsLedgerBatch.GENESIS_DIGEST

    fun replay(through: Long): Map<String, Any> {
        require(through > 0)
        val settings = SplitClusterSettings().node()
        require(settings.role == TradingServiceRole.FUNDS)
        val config = settings.configuration
        val node = settings.transport
        val member = SplitArchiveMember(node.memberId, node.driverDirectory, node.clusterDirectory)
        val projection = SplitArchiveProjection(TradingServiceRole.FUNDS, config, captureOrderQueryFacts = false)
        AeronSplitArchiveSource(listOf(member), settings.clusterId, config.resultTopologySha256, timeoutMs = 60_000).use { source ->
            var cursor = 0L
            while (cursor < through) {
                val page =
                    source.readThrough(cursor, through) { frame ->
                        for (batch in projection.applyLedger(frame)) {
                            check(batch.lineage == config.fundsLineage && batch.sequence == sequence + 1)
                            check(batch.followsLogPosition(position) && batch.logPosition == frame.position)
                            for (transaction in batch.transactions) record(transaction)
                            sequence = batch.sequence
                            position = batch.logPosition
                            digest = batch.digestAfter(digest)
                        }
                    }
                check(page.position > cursor && page.position <= through)
                cursor = page.position
            }
        }
        return mapOf(
            "logThrough" to through,
            "ledgerThrough" to sequence,
            "ledgerDigest" to digest,
            "transactionTypes" to counts.mapKeys { it.key.name },
            "accountPostings" to amounts.toSortedMap(),
        )
    }

    private fun record(transaction: LedgerTransaction) {
        counts.merge(transaction.transactionType, 1L, Long::plus)
        var btc = 0L
        var usdt = 0L
        for (posting in transaction.postings) {
            val signed = if (posting.side == LedgerPostingSide.CREDIT) posting.amount.value else -posting.amount.value
            when (posting.assetId.value) {
                "BTC" -> btc = Math.addExact(btc, signed)
                "USDT" -> usdt = Math.addExact(usdt, signed)
                else -> error("Unexpected asset: " + posting.assetId.value)
            }
            amounts[posting.accountId] = Math.addExact(amounts[posting.accountId] ?: 0L, signed)
        }
        check(btc == 0L && usdt == 0L)
    }
}
