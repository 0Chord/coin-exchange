package com.exchange.core.api.trading.infrastructure.history.snapshot.funds

import com.exchange.core.api.trading.infrastructure.codec.ledger.FundsLedgerBatchCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotInput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.trading.funding.ledger.FundsLedgerRecovery

internal object FundsLedgerSnapshotCodec {
    fun writeLedger(
        output: SnapshotOutput,
        ledger: FundsLedgerRecovery,
        snapshotPosition: Long,
    ) {
        require(ledger.retiredLogPosition <= snapshotPosition)
        output.writeBoolean(ledger.completeFromGenesis)
        output.writeLong(ledger.retiredThrough)
        output.writeLong(ledger.retiredLogPosition)
        output.text(ledger.retiredDigest)
        output.text(ledger.digest)
        output.writeInt(ledger.batches.size)
        for (batch in ledger.batches) {
            require(batch.logPosition <= snapshotPosition)
            FundsLedgerBatchCodec.write(output, batch)
        }
    }

    fun readLedger(
        input: SnapshotInput,
        snapshotPosition: Long,
    ): FundsLedgerRecovery {
        val completeFromGenesis = input.readBoolean()
        val retiredThrough = input.readLong()
        val retiredLogPosition = input.readLong()
        require(retiredLogPosition <= snapshotPosition)
        val retiredDigest = input.text()
        val digest = input.text()
        val batches =
            List(input.count(FundsLedgerRecovery.MAX_RETAINED_ENTRIES)) {
                val batch = FundsLedgerBatchCodec.read(input)
                require(batch.logPosition <= snapshotPosition)
                batch
            }
        return FundsLedgerRecovery(completeFromGenesis, retiredThrough, retiredLogPosition, retiredDigest, digest, batches)
    }
}
