package com.exchange.core.api.trading.infrastructure.codec.result

import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.LIMIT_FOK_ORIGIN_OFFSET
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.LIMIT_IOC_ORIGIN_OFFSET
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec.Companion.MARKET_ORIGIN_OFFSET
import com.exchange.core.common.Amount
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide

/** 한 묶음 안에서 원본 번호는 1부터 처음 등장한 순서로 부여하고 maker 수량은 직전 값과의 차이로 복원한다. */
internal class CompactOrderOrigins private constructor(
    private val input: CompactBatchInput,
    private val format: CompactResultFormat,
    private val anchor: FundsOrderDispatch,
    private val originCount: Int,
) {
    private val orders = ArrayList<FundsOrderDispatch>(originCount)
    private val previousMakerQuantity = LongArray(originCount + 1)
    private var nextReference = 1

    private fun readOrders() {
        val sequences = HashSet<Long>(originCount)
        orders.add(anchor)
        sequences.add(anchor.dispatchSequence)
        repeat(originCount - 1) {
            val sequence = input.readRelativeTo(anchor.dispatchSequence)
            val added = sequences.add(sequence)
            require(sequence > 0 && added) { "duplicate or invalid compact result origin" }
            orders.add(readOrder(sequence))
        }
    }

    fun readReference(): Int {
        val index = input.readUnsigned()
        require(index in 1L..originCount.toLong() && index <= nextReference) { "invalid compact result origin reference" }
        if (index.toInt() == nextReference) nextReference++
        return index.toInt()
    }

    fun order(reference: Int): FundsOrderDispatch = orders[reference - 1]

    fun readMakerQuantity(reference: Int): Long {
        val previous = previousMakerQuantity[reference]
        return if (previous == 0L) input.readUnsigned() else input.readRelativeTo(previous)
    }

    fun recordMakerQuantity(
        reference: Int,
        quantity: Long,
    ) {
        previousMakerQuantity[reference] = quantity
    }

    fun requireComplete() {
        require(nextReference == originCount + 1 && input.isAtEnd) { "unused compact result origin or trailing data" }
    }

    private fun readOrder(sequence: Long): FundsOrderDispatch {
        val userId = input.readUserId()
        val originType = input.readUnsigned()
        val marketOrigin = format == CompactResultFormat.MARKET && originType in 3L..4L
        val iocOrigin = format.hasImmediateLimitOrders && originType in 5L..6L
        val fokOrigin = format == CompactResultFormat.LIMIT_WITH_FOK && originType in 7L..8L
        val sideCode =
            when {
                marketOrigin -> originType - MARKET_ORIGIN_OFFSET
                iocOrigin -> originType - LIMIT_IOC_ORIGIN_OFFSET
                fokOrigin -> originType - LIMIT_FOK_ORIGIN_OFFSET
                else -> originType
            }
        val side =
            when (sideCode) {
                WireSide.BUY_VALUE.toLong() -> Side.BUY
                WireSide.SELL_VALUE.toLong() -> Side.SELL
                else -> throw IllegalArgumentException("invalid compact result side")
            }
        if (marketOrigin) {
            val reserve = Amount(input.readUnsigned())
            val quantity = if (side == Side.SELL) Quantity(reserve.value) else null
            val budget = if (side == Side.BUY) reserve else null
            return SparseOrderOrigin.restore(anchor, sequence, userId, side, null, quantity, reserve, Amount.ZERO, budget)
        }
        val price = Price(input.readUnsigned())
        val quantity = Quantity(input.readUnsigned())
        val reservedAmount = Amount(input.readUnsigned())
        val initialFee = Amount(input.readUnsigned())
        val timeInForce =
            when {
                fokOrigin -> TimeInForce.FOK
                iocOrigin -> TimeInForce.IOC
                else -> TimeInForce.GTC
            }
        return SparseOrderOrigin.restore(
            anchor,
            sequence,
            userId,
            side,
            price,
            quantity,
            reservedAmount,
            initialFee,
            timeInForce = timeInForce,
            stamp = if (format.policy) input.readPolicyStamp(requireNotNull(anchor.context.stamp)) else null,
        )
    }

    companion object {
        fun read(
            input: CompactBatchInput,
            format: CompactResultFormat,
            anchor: FundsOrderDispatch,
            originCount: Int,
        ): CompactOrderOrigins {
            val origins = CompactOrderOrigins(input, format, anchor, originCount)
            origins.readOrders()
            return origins
        }
    }
}
