package com.exchange.core.api.trading.infrastructure.history.snapshot

import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.CancelCode
import com.exchange.core.trading.request.CancelReceipt
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.topology.TradingMarketContext

internal object SnapshotOrderCodec {
    fun writeOrder(
        out: SnapshotOutput,
        o: OrderAdmissionInput,
    ) {
        out.text(o.marketId.value)
        out.text(o.orderId.value)
        out.text(o.userId.value)
        out.text(o.side.name)
        out.text(o.orderType.name)
        out.text(o.timeInForce.name)
        out.writeLong(o.price?.value ?: -1L)
        out.writeLong(o.quantity?.value ?: -1L)
        if (o.orderType == OrderType.MARKET) out.nullableLong(o.quoteBudget?.value)
        if (o.timeInForce == TimeInForce.GTD) out.writeLong(requireNotNull(o.expiresAtEpochMillis))
    }

    fun readOrder(
        i: SnapshotInput,
        version: Int,
    ): OrderAdmissionInput {
        val market = MarketId(i.text())
        val orderId = OrderId(i.text())
        val userId = UserId(i.text())
        val side = Side.valueOf(i.text())
        val orderType = OrderType.valueOf(i.text())
        val timeInForce = TimeInForce.valueOf(i.text())
        val price = i.readLong()
        val quantity = i.readLong()
        require(orderType != OrderType.MARKET || version >= 4) { "market order in a legacy snapshot" }
        val budget = if (orderType == OrderType.MARKET) i.nullableLong()?.let(::Amount) else null
        val expiresAt =
            if (timeInForce == TimeInForce.GTD) {
                require(version >= 5)
                i.readLong()
            } else {
                null
            }
        return OrderAdmissionInput(
            market,
            orderId,
            userId,
            side,
            orderType,
            timeInForce,
            price.takeIf { it != -1L }?.let(::Price),
            quantity.takeIf { it != -1L }?.let(::Quantity),
            budget,
            expiresAtEpochMillis = expiresAt,
        )
    }

    fun writeAppliedContext(
        out: SnapshotOutput,
        context: TradingMarketContext?,
    ) {
        out.writeBoolean(context != null)
        if (context != null) {
            require(context.stamp != null)
            out.blob(PolicyCodec.encodeContext(context), PolicyCodec.MAX_CONTEXT_BYTES)
        }
    }

    fun readAppliedContext(
        input: SnapshotInput,
        version: Int,
    ): TradingMarketContext? {
        if (version < BoundedTradingStateCodec.POLICY_VERSION || !input.presence()) return null
        return PolicyCodec.decodeContext(input.blob(PolicyCodec.MAX_CONTEXT_BYTES)).also { require(it.stamp != null) }
    }

    fun writeIntent(
        o: SnapshotOutput,
        i: OrderIntent,
        version: Int,
    ) {
        o.text(i.marketId.value)
        o.writeLong(i.expectedConfigurationVersion)
        o.text(i.side.name)
        o.text(i.orderType.name)
        o.text(i.timeInForce.name)
        o.writeLong(i.price?.value ?: -1L)
        o.writeLong(i.quantity?.value ?: -1L)
        if (i.orderType == OrderType.MARKET) o.nullableLong(i.quoteBudget?.value)
        if (i.timeInForce == TimeInForce.GTD) o.writeLong(requireNotNull(i.expiresAtEpochMillis))
        if (version >= BoundedTradingStateCodec.POLICY_VERSION) {
            o.nullableLong(i.expectedMarketRevision)
            o.nullableLong(i.expectedMemberRevision)
        }
    }

    fun readIntent(
        i: SnapshotInput,
        version: Int,
    ): OrderIntent {
        val marketId = MarketId(i.text())
        val configurationVersion = i.readLong()
        val side = Side.valueOf(i.text())
        val orderType = OrderType.valueOf(i.text())
        val timeInForce = TimeInForce.valueOf(i.text())
        val price = i.readLong()
        val quantity = i.readLong()
        require(orderType != OrderType.MARKET || version >= 4) { "market intent in a legacy snapshot" }
        val budget = if (orderType == OrderType.MARKET) i.nullableLong()?.let(::Amount) else null
        val expiresAt =
            if (timeInForce == TimeInForce.GTD) {
                require(version >= 5)
                i.readLong()
            } else {
                null
            }
        return OrderIntent(
            marketId,
            configurationVersion,
            side,
            orderType,
            timeInForce,
            price.takeIf { it != -1L }?.let(::Price),
            quantity.takeIf { it != -1L }?.let(::Quantity),
            budget,
            expiresAtEpochMillis = expiresAt,
            expectedMarketRevision = if (version >= BoundedTradingStateCodec.POLICY_VERSION) i.nullableLong() else null,
            expectedMemberRevision = if (version >= BoundedTradingStateCodec.POLICY_VERSION) i.nullableLong() else null,
        )
    }

    fun writeReceipt(
        o: SnapshotOutput,
        r: AdmissionReceipt,
        version: Int,
    ) {
        o.text(r.code.name)
        o.writeBoolean(r.orderId != null)
        r.orderId?.let { o.text(it.value) }
        o.writeBoolean(r.admissionSequence != null)
        r.admissionSequence?.let(o::writeLong)
        o.writeBoolean(r.marketAdmissionSequence != null)
        r.marketAdmissionSequence?.let(o::writeLong)
        o.writeBoolean(r.reason != null)
        r.reason?.let { o.text(it.name) }
        o.writeBoolean(r.insufficientBalance != null)
        r.insufficientBalance?.let { b ->
            o.text(b.assetId.value)
            o.writeLong(b.available.value)
            o.writeLong(b.required.value)
            o.writeLong(b.shortfall.value)
        }
        if (version >= BoundedTradingStateCodec.POLICY_VERSION) {
            o.writeBoolean(r.stamp != null)
            r.stamp?.let { o.blob(PolicyCodec.encodeStamp(it), PolicyCodec.MAX_STAMP_BYTES) }
        }
    }

    fun readReceipt(
        i: SnapshotInput,
        version: Int,
    ): AdmissionReceipt {
        val code = AdmissionCode.valueOf(i.text())
        val order = if (i.readBoolean()) OrderId(i.text()) else null
        val admission = if (i.readBoolean()) i.readLong() else null
        val market = if (i.readBoolean()) i.readLong() else null
        val reason = if (i.readBoolean()) OrderAdmissionResult.Reason.valueOf(i.text()) else null
        val shortage =
            if (i.readBoolean()) {
                OrderAdmissionResult.InsufficientBalance(
                    AssetId(i.text()),
                    Amount(i.readLong()),
                    Amount(i.readLong()),
                    Amount(i.readLong()),
                )
            } else {
                null
            }
        val stamp =
            if (version >= BoundedTradingStateCodec.POLICY_VERSION && i.presence()) {
                PolicyCodec.decodeStamp(i.blob(PolicyCodec.MAX_STAMP_BYTES))
            } else {
                null
            }
        return AdmissionReceipt(code, order, admission, market, shortage, reason, stamp)
    }

    fun writeCancelReceipt(
        o: SnapshotOutput,
        r: CancelReceipt,
    ) {
        o.text(r.code.name)
        o.writeBoolean(r.cancelId != null)
        r.cancelId?.let { o.text(it) }
        o.writeBoolean(r.targetOrderId != null)
        r.targetOrderId?.let { o.text(it.value) }
        o.writeBoolean(r.inputSequence != null)
        r.inputSequence?.let(o::writeLong)
        o.writeBoolean(r.reason != null)
        r.reason?.let { o.text(it) }
    }

    fun readCancelReceipt(i: SnapshotInput): CancelReceipt =
        CancelReceipt(
            CancelCode.valueOf(i.text()),
            if (i.readBoolean()) i.text() else null,
            if (i.readBoolean()) OrderId(i.text()) else null,
            if (i.readBoolean()) i.readLong() else null,
            if (i.readBoolean()) i.text() else null,
        )
}
