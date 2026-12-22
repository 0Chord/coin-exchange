package com.exchange.core.trading.funding.ledger

import com.exchange.core.ledger.transaction.LedgerTransaction
import com.exchange.core.trading.encoding.TradingDigest
import com.exchange.core.trading.request.topology.ClusterLineage
import java.util.HexFormat

/** 다음 분개 묶음에는 직전 해시 32바이트를 그대로 넣는다. 외부 기록과 비교할 때만 16진수로 변환한다. */
internal class FundsLedgerDigest private constructor(
    private val bytes: ByteArray,
) {
    fun hex(): String = HEX.formatHex(bytes)

    fun append(
        lineage: ClusterLineage,
        sequence: Long,
        logPosition: Long,
        transactions: List<LedgerTransaction>,
    ): FundsLedgerDigest {
        val next =
            TradingDigest.sha256 { output ->
                output.writeByte(1)
                output.writeBytes(bytes)
                output.writeLong(lineage.high)
                output.writeLong(lineage.low)
                output.writeLong(sequence)
                output.writeLong(logPosition)
                output.writeInt(transactions.size)
                for (transaction in transactions) writeTransaction(output, transaction)
            }
        return FundsLedgerDigest(next)
    }

    private fun writeTransaction(
        output: TradingDigest,
        transaction: LedgerTransaction,
    ) {
        output.writeText(transaction.ledgerTransactionId)
        output.writeText(transaction.sourceEventId)
        output.writeText(transaction.transactionType.name)
        output.writeLong(transaction.occurredAt.epochSecond)
        output.writeInt(transaction.occurredAt.nano)
        output.writeInt(transaction.postings.size)
        for (posting in transaction.postings) {
            output.writeText(posting.accountId)
            output.writeText(posting.assetId.value)
            output.writeText(posting.side.name)
            output.writeLong(posting.amount.value)
        }
    }

    companion object {
        private val HEX = HexFormat.of()
        val GENESIS = FundsLedgerDigest(ByteArray(32))

        fun validHex(value: String): Boolean = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

        fun fromHex(value: String): FundsLedgerDigest {
            require(validHex(value))
            return FundsLedgerDigest(HEX.parseHex(value))
        }
    }
}
