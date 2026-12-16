package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.RECOVERY_PAGE_ROWS
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.request.topology.ClusterLineage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

internal class QuerySourceOutput(
    source: ByteArrayOutputStream,
) : DataOutputStream(source) {
    fun writeSettlementProgress(progress: QueryFactsProgress?) {
        writeBoolean(progress != null)
        if (progress == null) return
        writeLong(progress.issued)
        writeLong(progress.retiredThrough)
        writeInt(progress.retainedEntries)
        writeLong(progress.retainedBytes)
    }

    fun writeLedgerProgress(progress: FundsLedgerProgress?) {
        writeBoolean(progress != null)
        if (progress == null) return
        writeLong(progress.issued)
        writeLong(progress.retiredThrough)
        writeBoolean(progress.completeFromGenesis)
        text(progress.digest)
    }

    fun writeRecovery(recovery: OrderQueryRecovery?) {
        writeBoolean(recovery != null)
        if (recovery == null) return
        require(recovery.orders.size <= RECOVERY_PAGE_ROWS && recovery.balances.size <= RECOVERY_PAGE_ROWS - recovery.orders.size)
        require(recovery.nextOffset == null || recovery.orders.size + recovery.balances.size == RECOVERY_PAGE_ROWS)
        writeInt(recovery.nextOffset ?: -1)
        writeLong(recovery.logPosition)
        writeLong(recovery.issued)
        writeLong(recovery.matchingAppliedThrough)
        writeLong(recovery.resultThrough)
        writeInt(recovery.orders.size)
        for (order in recovery.orders) {
            text(order.orderId.value)
            text(order.userId.value)
            writeLong(order.remainingQuantity?.value ?: -1L)
            writeBoolean(order.assetId != null)
            if (order.assetId != null) {
                text(order.assetId.value)
                writeLong(checkNotNull(order.hold).value)
            }
            require(size() <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
        }
        writeInt(recovery.balances.size)
        for (balance in recovery.balances) {
            text(balance.userId.value)
            text(balance.assetId.value)
            writeLong(balance.available.value)
            writeLong(balance.hold.value)
            require(size() <= SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
        }
    }

    fun text(value: String) {
        require(value.isNotBlank() && value.toByteArray().size <= 256)
        writeUTF(value)
    }

    fun market(value: String?) {
        writeBoolean(value != null)
        value?.let { text(it) }
    }

    fun lineage(value: ClusterLineage) {
        writeLong(value.high)
        writeLong(value.low)
    }
}
