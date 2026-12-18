package com.exchange.core.api.trading.infrastructure.codec.bounded

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec.Companion.MAX_BODY_BYTES
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedAdmissionReceipt
import com.exchange.core.api.trading.infrastructure.codec.generated.InsufficientBalance
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.trading.admission.OrderAdmissionResult
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.request.AdmissionCode
import com.exchange.core.trading.request.AdmissionReceipt
import com.exchange.core.trading.request.topology.ClusterLineage
import com.google.protobuf.ByteString
import java.time.Instant
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingReply as WireResponse

internal object BoundedResponseMapper {
    fun toWire(response: BoundedTradingReply): WireResponse {
        val b =
            WireResponse
                .newBuilder()
                .setCorrelationId(
                    response.correlationId,
                ).setCode(AdmissionMessageFormat.text(response.code))
                .setAppliedLogPosition(response.appliedLogPosition)
        response.admission?.let { r ->
            val a = BoundedAdmissionReceipt.newBuilder().setCode(r.code.name)
            r.orderId?.let { a.orderId = AdmissionMessageFormat.text(it.value) }
            r.admissionSequence?.let { a.admissionSequence = it }
            r.marketAdmissionSequence?.let { a.marketSequence = it }
            r.stamp?.let { a.policyStamp = ByteString.copyFrom(PolicyCodec.encodeStamp(it)) }
            r.reason?.let { a.reason = it.name }
            r.insufficientBalance?.let { v ->
                a.insufficientBalance =
                    InsufficientBalance
                        .newBuilder()
                        .setAssetId(AdmissionMessageFormat.text(v.assetId.value))
                        .setAvailable(v.available.value)
                        .setRequired(v.required.value)
                        .setShortfall(v.shortfall.value)
                        .build()
            }
            b.admission = a.build()
        }
        response.epoch?.let { b.epoch = it }
        response.retiredThrough?.let { b.retiredThrough = it }
        response.lifecycle?.let { b.lifecycle = AdmissionMessageFormat.text(it) }
        response.lastAdmissionSequence?.let { b.lastAdmissionSequence = it }
        response.lineage?.let {
            b.lineageHigh = it.high
            b.lineageLow = it.low
        }
        response.funding?.let { r ->
            b.funding =
                com.exchange.core.api.trading.infrastructure.codec.generated.DevelopmentBalancePrepared
                    .newBuilder()
                    .setPreparationId(
                        AdmissionMessageFormat.text(r.opening.preparationId),
                    ).setUserId(AdmissionMessageFormat.text(r.opening.userId.value))
                    .setAssetId(AdmissionMessageFormat.text(r.opening.assetId.value))
                    .setAmount(
                        r.opening.amount.value,
                    ).setLedgerTransactionId(AdmissionMessageFormat.text(r.ledgerTransactionId))
                    .setOccurredAtEpochSecond(r.occurredAt.epochSecond)
                    .setOccurredAtNano(r.occurredAt.nano)
                    .setAlreadyPrepared(r.alreadyPrepared)
                    .build()
        }
        response.markets.forEach { p ->
            b.addMarkets(
                com.exchange.core.api.trading.infrastructure.codec.generated.BoundedMarketProgress
                    .newBuilder()
                    .setMarketId(AdmissionMessageFormat.text(p.marketId))
                    .setLastAssigned(p.lastAssigned)
                    .setExecutedThrough(p.executedThrough),
            )
        }
        return b.build()
    }

    fun fromWire(w: WireResponse): BoundedTradingReply =
        AdmissionMessageFormat.readValues {
            require(w.serializedSize in 1..MAX_BODY_BYTES)
            AdmissionMessageFormat.verifyKnownFields(w)
            require(w.hasCorrelationId() && w.hasCode() && w.hasAppliedLogPosition())
            require(w.hasLineageHigh() == w.hasLineageLow()) { "incomplete response lineage" }
            val receipt =
                if (w.hasAdmission()) {
                    val a = w.admission
                    AdmissionMessageFormat.verifyKnownFields(a)
                    require(a.hasCode())
                    val shortage =
                        if (a.hasInsufficientBalance()) {
                            val v = a.insufficientBalance
                            AdmissionMessageFormat.verifyKnownFields(v)
                            require(v.hasAssetId() && v.hasAvailable() && v.hasRequired() && v.hasShortfall())
                            OrderAdmissionResult.InsufficientBalance(
                                AssetId(AdmissionMessageFormat.text(v.assetId)),
                                Amount(v.available),
                                Amount(v.required),
                                Amount(v.shortfall),
                            )
                        } else {
                            null
                        }
                    AdmissionReceipt(
                        AdmissionCode.valueOf(a.code),
                        if (a.hasOrderId()) OrderId(AdmissionMessageFormat.text(a.orderId)) else null,
                        if (a.hasAdmissionSequence()) a.admissionSequence else null,
                        if (a.hasMarketSequence()) a.marketSequence else null,
                        shortage,
                        if (a.hasReason()) OrderAdmissionResult.Reason.valueOf(a.reason) else null,
                        if (a.hasPolicyStamp()) PolicyCodec.decodeStamp(a.policyStamp.toByteArray()) else null,
                    )
                } else {
                    null
                }
            val funding =
                if (w.hasFunding()) {
                    val f = w.funding
                    AdmissionMessageFormat.verifyKnownFields(f)
                    require(
                        f.hasPreparationId() && f.hasUserId() && f.hasAssetId() && f.hasAmount() && f.hasLedgerTransactionId() &&
                            f.hasOccurredAtEpochSecond() &&
                            f.hasOccurredAtNano() &&
                            f.hasAlreadyPrepared(),
                    )
                    require(f.occurredAtNano in 0..999_999_999)
                    com.exchange.core.ledger.opening.OpeningBalanceResult(
                        OpeningBalance(
                            AdmissionMessageFormat.text(f.preparationId),
                            UserId(AdmissionMessageFormat.text(f.userId)),
                            AssetId(AdmissionMessageFormat.text(f.assetId)),
                            Amount(f.amount),
                        ),
                        AdmissionMessageFormat.text(f.ledgerTransactionId),
                        Instant.ofEpochSecond(f.occurredAtEpochSecond, f.occurredAtNano.toLong()),
                        f.alreadyPrepared,
                    )
                } else {
                    null
                }
            BoundedTradingReply(
                w.correlationId,
                AdmissionMessageFormat.text(w.code),
                w.appliedLogPosition,
                receipt,
                if (w.hasEpoch()) w.epoch else null,
                if (w.hasRetiredThrough()) w.retiredThrough else null,
                w.marketsList.map { p ->
                    AdmissionMessageFormat.verifyKnownFields(p)
                    require(p.hasMarketId() && p.hasLastAssigned() && p.hasExecutedThrough())
                    BoundedMarketProgress(AdmissionMessageFormat.text(p.marketId), p.lastAssigned, p.executedThrough)
                },
                if (w.hasLifecycle()) AdmissionMessageFormat.text(w.lifecycle) else null,
                if (w.hasLastAdmissionSequence()) w.lastAdmissionSequence else null,
                funding,
                if (w.hasLineageHigh() && w.hasLineageLow()) ClusterLineage(w.lineageHigh, w.lineageLow) else null,
            )
        }
}
