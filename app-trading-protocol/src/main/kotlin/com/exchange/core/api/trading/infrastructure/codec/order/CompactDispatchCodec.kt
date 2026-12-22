package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.BatchPolicyStamp
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMMAND_KIND
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMPACT_LIMIT_DISPATCH_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMPACT_MARKET_DISPATCH_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_BATCH_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MIN_COMPACT_DISPATCH_ENTRIES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.POLICY_LIMIT_DISPATCH_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SCHEMA
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.SHARED_BATCH_PREFIX_BYTES
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.order.reservation.ReservationRequirement
import com.exchange.core.order.reservation.ReservedLimitOrder
import com.exchange.core.order.reservation.ReservedMarketBuy
import com.exchange.core.order.reservation.ReservedMarketSell
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.TradingIdentifiers
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class CompactDispatchCodec(
    private val frame: OrderDeliveryFrame,
    private val single: OrderCommandCodec,
) {
    fun encodeCompactDispatch(
        correlationId: Long,
        inputs: List<FundsOrderDispatch>,
        fromIndex: Int,
        end: Int,
        frameLimit: Int,
    ): Pair<ByteArray, Int>? {
        val anchor = inputs[fromIndex]
        val market = anchor.order.orderType == OrderType.MARKET
        val stamped = anchor.context.stamp != null
        if (market && stamped) return null
        val policyBytes = if (stamped) BatchPolicyStamp.HASH_BYTES else 0
        val limitRequirement =
            if (market) {
                if (compactMarketDispatchAmount(anchor, anchor) == null) return null
                null
            } else {
                compactLimitRequirement(anchor) ?: return null
            }
        val seed = single.encode(correlationId, SplitOrderDeliveryCommand.Apply(anchor))
        var length = HEADER_BYTES + SHARED_BATCH_PREFIX_BYTES + seed.size
        var count = 1
        for (index in fromIndex + 1 until end) {
            val entry = inputs[index]
            val previous = inputs[index - 1]
            if (entry.dispatchSequence - 1 != previous.dispatchSequence ||
                entry.admissionSequence <= previous.admissionSequence ||
                entry.marketAdmissionSequence - 1 != previous.marketAdmissionSequence
            ) {
                return null
            }
            val amount =
                if (limitRequirement == null) {
                    compactMarketDispatchAmount(anchor, entry) ?: break
                } else {
                    if (!compactLimitDispatchMatches(anchor, entry, limitRequirement)) break
                    if (stamped) entry.requirePolicyOrigin()
                    null
                }
            val commonBytes =
                CodedOutputStream.computeUInt64SizeNoTag(entry.admissionSequence) +
                    CodedOutputStream.computeStringSizeNoTag(OrderWireChecks.text(entry.order.userId.value))
            val rowBytes =
                if (amount == null) {
                    commonBytes + policyBytes
                } else {
                    commonBytes + CodedOutputStream.computeUInt64SizeNoTag(entry.marketAdmissionSequence) +
                        CodedOutputStream.computeUInt64SizeNoTag(amount)
                }
            if (rowBytes > frameLimit - length) break
            length += rowBytes
            count++
        }
        if (count < MIN_COMPACT_DISPATCH_ENTRIES) return null
        val version =
            when {
                market -> COMPACT_MARKET_DISPATCH_VERSION
                stamped -> POLICY_LIMIT_DISPATCH_VERSION
                else -> COMPACT_LIMIT_DISPATCH_VERSION
            }
        val bytes = ByteArray(length)
        val prefix =
            ByteBuffer
                .wrap(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putShort((length - HEADER_BYTES).toShort())
                .putShort(COMMAND_KIND.toShort())
                .putShort(SCHEMA.toShort())
                .putShort(version.toShort())
                .put(count.toByte())
                .putShort(seed.size.toShort())
                .put(seed)
        val output = CodedOutputStream.newInstance(bytes, prefix.position(), length - prefix.position())
        for (index in fromIndex + 1 until fromIndex + count) {
            val entry = inputs[index]
            output.writeUInt64NoTag(entry.admissionSequence)
            if (market) output.writeUInt64NoTag(entry.marketAdmissionSequence)
            output.writeStringNoTag(entry.order.userId.value)
            if (market) output.writeUInt64NoTag(entry.reservation.reservedAmount.value)
            if (stamped) BatchPolicyStamp.writeHash(output, requireNotNull(entry.context.stamp))
        }
        output.checkNoSpaceLeft()
        return bytes to count
    }

    private fun compactLimitRequirement(anchor: FundsOrderDispatch): ReservationRequirement? {
        val reservation = anchor.reservation
        val market = anchor.context.market
        val asset = if (anchor.order.side == Side.BUY) market.quoteAssetId else market.baseAssetId
        val fee = reservation.initialFeeReserveAmount
        val requirement = ReservationRequirement(asset, Amount(reservation.reservedAmount.value - fee.value), fee)
        return requirement.takeIf { compactLimitDispatchMatches(anchor, anchor, it) }
    }

    private fun compactLimitDispatchMatches(
        anchor: FundsOrderDispatch,
        entry: FundsOrderDispatch,
        requirement: ReservationRequirement,
    ): Boolean {
        val order = entry.order
        if (!entry.context.hasSamePolicy(anchor.context)) return false
        return entry.formatVersion == 2 && !entry.isCancellation && entry.stream == anchor.stream &&
            order.marketId == anchor.stream.marketId && order.marketId == anchor.context.market.marketId &&
            order.orderType == OrderType.LIMIT && order.timeInForce == TimeInForce.GTC && order.expiresAtEpochMillis == null &&
            order.side == anchor.order.side && order.price != null && order.price == anchor.order.price &&
            order.quantity != null && order.quantity == anchor.order.quantity && order.quoteBudget == null &&
            entry.marketAdmissionSequence in 1..entry.dispatchSequence && entry.marketAdmissionSequence <= entry.admissionSequence &&
            TradingIdentifiers.matchesOrder(order.orderId, anchor.stream.fundsLineage, entry.admissionSequence) &&
            entry.reservation.matchesInitial(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                order.price,
                order.quantity,
                requirement,
                entry.context.feePolicySnapshot,
            )
    }

    private fun compactMarketDispatchAmount(
        anchor: FundsOrderDispatch,
        entry: FundsOrderDispatch,
    ): Long? {
        val order = entry.order
        val market = anchor.context.market
        if (entry.formatVersion != 2 || entry.isCancellation || entry.stream != anchor.stream || entry.context != anchor.context ||
            market.marketOrderProtectionBps == null || order.marketId != market.marketId || order.marketId != anchor.stream.marketId ||
            order.orderType != OrderType.MARKET || order.timeInForce != TimeInForce.IOC || order.side != anchor.order.side ||
            order.price != null || entry.marketAdmissionSequence !in 1..entry.dispatchSequence ||
            entry.marketAdmissionSequence > entry.admissionSequence ||
            !TradingIdentifiers.matchesOrder(order.orderId, anchor.stream.fundsLineage, entry.admissionSequence)
        ) {
            return null
        }
        val asset: AssetId
        val amount: Amount
        if (order.side == Side.BUY) {
            if (order.quantity != null) return null
            amount = order.quoteBudget ?: return null
            market.requireInitialBudget(amount)
            asset = market.quoteAssetId
        } else {
            if (order.quoteBudget != null) return null
            val quantity = order.quantity ?: return null
            if (quantity.value % market.entryStep != 0L) return null
            amount = Amount(quantity.value)
            asset = market.baseAssetId
        }
        if (amount.isZero()) return null
        val original =
            entry.reservation.matchesInitial(
                order.marketId,
                order.orderId,
                order.userId,
                order.side,
                null,
                order.quantity,
                ReservationRequirement(asset, amount, Amount.ZERO),
                entry.context.feePolicySnapshot,
                OrderType.MARKET,
                order.quoteBudget,
            )
        return amount.value.takeIf { original }
    }

    /** 공통 시장·정책은 기존 Apply의 검사를 거치며, 모든 행을 읽기 전에는 적용 명령을 돌려주지 않는다. */
    fun decodeCompactDispatch(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        version: Int,
    ): SplitOrderDeliveryEnvelope {
        require(length > HEADER_BYTES + SHARED_BATCH_PREFIX_BYTES + HEADER_BYTES)
        frame.validate(bytes, offset, length, COMMAND_KIND, version)
        val market = version == COMPACT_MARKET_DISPATCH_VERSION
        val prefix = ByteBuffer.wrap(bytes, offset + HEADER_BYTES, length - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val count = prefix.get().toInt() and 255
        require(count in MIN_COMPACT_DISPATCH_ENTRIES..MAX_BATCH_ENTRIES)
        val seedLength = prefix.short.toInt() and 65_535
        require(seedLength in HEADER_BYTES + 1..prefix.remaining())
        frame.validate(bytes, prefix.position(), seedLength, COMMAND_KIND)
        val seed = single.decode(bytes, prefix.position(), seedLength)
        val anchor = requireNotNull((seed.command as? SplitOrderDeliveryCommand.Apply)?.input) { "compact dispatch seed is not an Apply" }
        val stamp = anchor.context.stamp
        require((stamp != null) == (version == POLICY_LIMIT_DISPATCH_VERSION)) { "dispatch policy and batch version differ" }
        val eligible = if (market) compactMarketDispatchAmount(anchor, anchor) != null else compactLimitRequirement(anchor) != null
        require(eligible && anchor.dispatchSequence <= Long.MAX_VALUE - (count - 1))
        val rowsOffset = prefix.position() + seedLength
        val input = CodedInputStream.newInstance(bytes, rowsOffset, offset + length - rowsOffset)
        val isBuy = anchor.order.side == Side.BUY
        val entries = ArrayList<FundsOrderDispatch>(count)
        entries.add(anchor)
        var previousAdmission = anchor.admissionSequence
        var previousMarketAdmission = anchor.marketAdmissionSequence
        repeat(count - 1) { index ->
            val dispatchSequence = anchor.dispatchSequence + index + 1L
            val admissionSequence = BatchRowReader.readRowSequence(input)
            val marketSequence = if (market) BatchRowReader.readRowSequence(input) else previousMarketAdmission + 1
            require(
                admissionSequence > previousAdmission && marketSequence - 1 == previousMarketAdmission &&
                    marketSequence <= admissionSequence && marketSequence <= dispatchSequence,
            )
            val user = UserId(BatchRowReader.readRowText(input, bytes, rowsOffset, offset + length))
            val amount = if (market) Amount(BatchRowReader.readRowSequence(input)) else anchor.reservation.reservedAmount
            val quantity =
                when {
                    !market -> anchor.order.quantity
                    isBuy -> null
                    else -> Quantity(amount.value).also { anchor.context.market.requireEntryQuantity(it) }
                }
            val budget = amount.takeIf { market && isBuy }
            if (budget != null) anchor.context.market.requireInitialBudget(budget)
            val id = TradingIdentifiers.order(anchor.stream.fundsLineage, admissionSequence)
            val reservationOrder =
                when (val order = anchor.reservation.order) {
                    is ReservedLimitOrder -> order
                    is ReservedMarketBuy -> ReservedMarketBuy(amount)
                    is ReservedMarketSell -> ReservedMarketSell(requireNotNull(quantity))
                }
            val context = if (stamp == null) anchor.context else anchor.context.copy(stamp = BatchPolicyStamp.readWithHash(input, stamp))
            val entry =
                anchor.copy(
                    context = context,
                    dispatchSequence = dispatchSequence,
                    admissionSequence = admissionSequence,
                    marketAdmissionSequence = marketSequence,
                    order = anchor.order.copy(orderId = id, userId = user, quantity = quantity, quoteBudget = budget),
                    reservation =
                        anchor.reservation.copy(
                            orderId = id,
                            userId = user,
                            order = reservationOrder,
                            reservedAmount = amount,
                            remainingAmount = amount,
                        ),
                )
            if (stamp != null) entry.requirePolicyOrigin()
            entries.add(entry)
            previousAdmission = admissionSequence
            previousMarketAdmission = marketSequence
        }
        require(input.isAtEnd) { "trailing compact dispatch bytes" }
        return SplitOrderDeliveryEnvelope(seed.correlationId, SplitOrderDeliveryCommand.ApplyBatch(entries))
    }
}
