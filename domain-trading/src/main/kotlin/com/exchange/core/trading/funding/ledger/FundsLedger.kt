package com.exchange.core.trading.funding.ledger

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.request.topology.ClusterLineage

/** 커밋을 확인받기 전까지 필요한 분개만 같은 자금 소유 스레드에 보관한다. */
internal class FundsLedger(
    private val lineage: ClusterLineage,
    private val completeFromGenesis: Boolean = true,
) {
    private data class Retained(
        val batch: FundsLedgerBatch,
        val digest: String,
    )

    private var retiredThrough = 0L
    private var retiredLogPosition = 0L
    private var retiredDigest = FundsLedgerBatch.GENESIS_DIGEST
    private var issued = 0L
    private var lastLogPosition = 0L
    private var digest = FundsLedgerBatch.GENESIS_DIGEST
    private var retainedBytes = 0L
    private val retained = linkedMapOf<Long, Retained>()

    fun prepare(
        atLogPosition: Long,
        transactions: List<LedgerTransaction>,
        leaveRoomForResult: Boolean = false,
    ): FundsLedgerBatch? {
        val batch = FundsLedgerBatch(lineage, Math.addExact(issued, 1L), atLogPosition, transactions)
        require(batch.followsLogPosition(lastLogPosition)) { "자금 원장 위치가 올바르지 않습니다" }
        // DB가 밀려도 앞서 접수된 주문의 정산·반환이 먼저 진행될 수 있게 여유를 둔다.
        val spareEntries = if (leaveRoomForResult) 1 else 0
        val spareBytes = if (leaveRoomForResult) FundsLedgerBatch.MAX_CANONICAL_BYTES else 0L
        val entryLimit = FundsLedgerRecovery.MAX_RETAINED_ENTRIES - spareEntries
        val byteLimit = FundsLedgerRecovery.MAX_RETAINED_BYTES - spareBytes
        if (retained.size >= entryLimit || batch.canonicalBytes > byteLimit - retainedBytes) return null
        return batch
    }

    fun record(batch: FundsLedgerBatch) {
        require(batch.lineage == lineage && batch.sequence == Math.addExact(issued, 1L) && batch.followsLogPosition(lastLogPosition))
        require(retained.size < FundsLedgerRecovery.MAX_RETAINED_ENTRIES)
        require(batch.canonicalBytes <= FundsLedgerRecovery.MAX_RETAINED_BYTES - retainedBytes)
        val nextDigest = batch.digestAfter(digest)
        retained[batch.sequence] = Retained(batch, nextDigest)
        issued = batch.sequence
        lastLogPosition = batch.logPosition
        digest = nextDigest
        retainedBytes += batch.canonicalBytes
    }

    fun read(sequence: Long): FundsLedgerBatch? = retained[sequence]?.batch

    fun progress(): FundsLedgerProgress = FundsLedgerProgress(issued, retiredThrough, completeFromGenesis, digest)

    fun acknowledge(through: Long): Boolean {
        if (through !in 0..issued) return false
        val entries = retained.values.iterator()
        while (entries.hasNext()) {
            val (batch, batchDigest) = entries.next()
            if (batch.sequence > through) break
            retiredThrough = batch.sequence
            retiredLogPosition = batch.logPosition
            retiredDigest = batchDigest
            retainedBytes -= batch.canonicalBytes
            entries.remove()
        }
        return true
    }

    fun snapshot(): FundsLedgerRecovery =
        FundsLedgerRecovery(
            completeFromGenesis,
            retiredThrough,
            retiredLogPosition,
            retiredDigest,
            digest,
            retained.values.map { it.batch },
        )

    fun restore(saved: FundsLedgerRecovery) {
        require(issued == 0L && saved.completeFromGenesis == completeFromGenesis)
        require(saved.retiredThrough >= 0 && saved.retiredLogPosition >= 0)
        require(FundsLedgerBatch.validDigest(saved.retiredDigest) && FundsLedgerBatch.validDigest(saved.digest))
        if (saved.retiredThrough == 0L) {
            require(saved.retiredLogPosition == 0L && saved.retiredDigest == FundsLedgerBatch.GENESIS_DIGEST)
        } else {
            require(saved.retiredLogPosition > 0L && saved.retiredDigest != FundsLedgerBatch.GENESIS_DIGEST)
        }
        retiredThrough = saved.retiredThrough
        retiredLogPosition = saved.retiredLogPosition
        retiredDigest = saved.retiredDigest
        issued = retiredThrough
        lastLogPosition = retiredLogPosition
        digest = retiredDigest
        for (batch in saved.batches) record(batch)
        require(digest == saved.digest) { "자금 원장 복구 검증값이 다릅니다" }
    }
}
