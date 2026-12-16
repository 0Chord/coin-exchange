package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.MAX_CONTROL_BYTES
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.MAX_MARKETS
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.RECOVERY_PAGE_ROWS
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.ledger.balance.Balance
import com.exchange.core.trading.funding.ledger.FundsLedgerProgress
import com.exchange.core.trading.history.query.QueryFactsProgress
import com.exchange.core.trading.request.topology.ClusterLineage
import java.io.ByteArrayInputStream
import java.io.DataInputStream

internal class QuerySourceInput(
    source: ByteArrayInputStream,
) : DataInputStream(source) {
    fun readProgress(includesSettlement: Boolean): List<OrderQuerySourceProgress> {
        val progress =
            List(count(MAX_MARKETS + 1)) {
                val marketProgress =
                    OrderQuerySourceProgress(
                        market = market(),
                        issued = readLong(),
                        retiredThrough = readLong(),
                        financialThrough = readLong(),
                        settlement = if (includesSettlement) readSettlementProgress() else null,
                    )
                require(marketProgress.retiredThrough in 0..marketProgress.issued && marketProgress.financialThrough >= 0)
                marketProgress
            }
        require(progress.map { it.market }.distinct().size == progress.size)
        return progress
    }

    fun readSettlementProgress(): QueryFactsProgress? {
        if (!readBoolean()) return null
        val progress = QueryFactsProgress(readLong(), readLong(), readInt(), readLong())
        require(progress.retiredThrough in 0..progress.issued)
        require(progress.retainedEntries.toLong() == progress.issued - progress.retiredThrough && progress.retainedBytes >= 0)
        return progress
    }

    fun readLedgerProgress(): FundsLedgerProgress? {
        if (!readBoolean()) return null
        val issued = readLong()
        val retiredThrough = readLong()
        val completeFromGenesis = readBoolean()
        val digest = text()
        require(retiredThrough in 0..issued && digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        return FundsLedgerProgress(issued, retiredThrough, completeFromGenesis, digest)
    }

    fun readRecovery(): OrderQueryRecovery? {
        if (!readBoolean()) return null
        val next = readInt()
        require(next == -1 || next > 0)
        val position = readLong()
        val issued = readLong()
        val matchingAppliedThrough = readLong()
        val resultThrough = readLong()
        val orders =
            List(count(RECOVERY_PAGE_ROWS)) {
                val orderId = OrderId(text())
                val userId = UserId(text())
                val quantityValue = readLong()
                require(quantityValue == -1L || quantityValue > 0) { "invalid recovery quantity" }
                val remainingQuantity = if (quantityValue == -1L) null else Quantity(quantityValue)
                if (readBoolean()) {
                    val asset = AssetId(text())
                    val hold = Amount(readLong())
                    OrderQueryRecoveryOrder(orderId, userId, remainingQuantity, asset, hold)
                } else {
                    OrderQueryRecoveryOrder(orderId, userId, remainingQuantity)
                }
            }
        val balances =
            List(count(RECOVERY_PAGE_ROWS - orders.size)) {
                Balance(UserId(text()), AssetId(text()), Amount(readLong()), Amount(readLong()))
            }
        require(next == -1 || orders.size + balances.size == RECOVERY_PAGE_ROWS)
        return OrderQueryRecovery(position, issued, matchingAppliedThrough, resultThrough, orders, balances, next.takeIf { it >= 0 })
    }

    fun text(): String {
        val value = readUTF()
        require(value.isNotBlank() && value.toByteArray().size <= 256)
        return value
    }

    fun market(): String? = if (readBoolean()) text() else null

    fun lineage() = ClusterLineage(high = readLong(), low = readLong())

    fun count(maximum: Int): Int {
        val count = readInt()
        require(count in 0..maximum)
        return count
    }

    fun blob(): ByteArray {
        val bytes = ByteArray(count(MAX_CONTROL_BYTES))
        readFully(bytes)
        return bytes
    }
}
