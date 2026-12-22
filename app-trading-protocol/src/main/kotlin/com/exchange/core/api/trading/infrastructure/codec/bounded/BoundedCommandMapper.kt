package com.exchange.core.api.trading.infrastructure.codec.bounded

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec.Companion.MAX_BODY_BYTES
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec.Companion.MAX_MANIFEST_BYTES
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedAcknowledge
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedExecute
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedOrderCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedQuarantine
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedRotateEpoch
import com.exchange.core.api.trading.infrastructure.codec.generated.DevelopmentBalanceCommand
import com.exchange.core.api.trading.infrastructure.codec.requireOrderInputFields
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalance
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.OrderIntent
import com.exchange.core.trading.request.RequestToken
import com.exchange.core.trading.request.execution.ExecuteAdmission
import com.exchange.core.trading.request.topology.ClusterLineage
import com.google.protobuf.ByteString
import java.time.Instant
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingCommand as WireCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.OrderType as WireOrderType
import com.exchange.core.api.trading.infrastructure.codec.generated.Side as WireSide
import com.exchange.core.api.trading.infrastructure.codec.generated.TimeInForce as WireTimeInForce

internal object BoundedCommandMapper {
    fun toWire(
        correlationId: Long,
        command: BoundedTradingCommand,
    ): WireCommand {
        val builder = WireCommand.newBuilder().setCorrelationId(correlationId)
        when (command) {
            is BoundedTradingCommand.Initialize -> {
                require(command.manifest.size in 1..MAX_MANIFEST_BYTES) { "bounded initialization manifest exceeds byte limit" }
                builder.initializeManifest = ByteString.copyFrom(command.manifest)
            }

            is BoundedTradingCommand.Admit -> {
                builder.admission = encodeAdmission(command)
            }

            is BoundedTradingCommand.Acknowledge -> {
                builder.acknowledge =
                    BoundedAcknowledge
                        .newBuilder()
                        .setUserId(
                            AdmissionMessageFormat.text(command.userId.value),
                        ).setChannel(command.channel)
                        .setEpoch(command.epoch)
                        .setThrough(command.through)
                        .build()
            }

            is BoundedTradingCommand.Rotate -> {
                builder.rotateEpoch =
                    BoundedRotateEpoch
                        .newBuilder()
                        .setUserId(AdmissionMessageFormat.text(command.userId.value))
                        .setChannel(command.channel)
                        .setExpectedEpoch(command.expectedEpoch)
                        .build()
            }

            is BoundedTradingCommand.Execution -> {
                builder.execution = encodeExecution(command)
            }

            is BoundedTradingCommand.Funding -> {
                builder.funding = encodeFunding(command)
            }

            is BoundedTradingCommand.Quarantine -> {
                builder.quarantine =
                    BoundedQuarantine
                        .newBuilder()
                        .setIncidentPosition(command.incidentPosition)
                        .setReason(AdmissionMessageFormat.text(command.reason))
                        .build()
            }

            BoundedTradingCommand.Progress -> {
                builder.progress = true
            }
        }
        return builder.build()
    }

    fun fromWire(wire: WireCommand): BoundedCommandEnvelope =
        AdmissionMessageFormat.readValues {
            require(wire.serializedSize in 1..MAX_BODY_BYTES)
            AdmissionMessageFormat.verifyKnownFields(wire)
            require(wire.hasCorrelationId()) { "missing correlation" }
            val command: BoundedTradingCommand =
                when (wire.bodyCase) {
                    WireCommand.BodyCase.INITIALIZE_MANIFEST -> {
                        val manifest = wire.initializeManifest.toByteArray()
                        require(manifest.size in 1..MAX_MANIFEST_BYTES) { "bounded initialization manifest exceeds byte limit" }
                        BoundedTradingCommand.Initialize(manifest)
                    }

                    WireCommand.BodyCase.ADMISSION -> {
                        decodeAdmission(wire.admission)
                    }

                    WireCommand.BodyCase.ACKNOWLEDGE -> {
                        val message = wire.acknowledge
                        AdmissionMessageFormat.verifyKnownFields(message)
                        require(message.hasUserId() && message.hasChannel() && message.hasEpoch() && message.hasThrough())
                        BoundedTradingCommand.Acknowledge(
                            UserId(AdmissionMessageFormat.text(message.userId)),
                            message.channel,
                            message.epoch,
                            message.through,
                        )
                    }

                    WireCommand.BodyCase.ROTATE_EPOCH -> {
                        val message = wire.rotateEpoch
                        AdmissionMessageFormat.verifyKnownFields(message)
                        require(message.hasUserId() && message.hasChannel() && message.hasExpectedEpoch())
                        BoundedTradingCommand.Rotate(
                            UserId(AdmissionMessageFormat.text(message.userId)),
                            message.channel,
                            message.expectedEpoch,
                        )
                    }

                    WireCommand.BodyCase.EXECUTION -> {
                        decodeExecution(wire.execution)
                    }

                    WireCommand.BodyCase.FUNDING -> {
                        decodeFunding(wire.funding)
                    }

                    WireCommand.BodyCase.PROGRESS -> {
                        require(wire.progress)
                        BoundedTradingCommand.Progress
                    }

                    WireCommand.BodyCase.QUARANTINE -> {
                        val message = wire.quarantine
                        AdmissionMessageFormat.verifyKnownFields(message)
                        require(message.hasIncidentPosition() && message.hasReason())
                        BoundedTradingCommand.Quarantine(message.incidentPosition, AdmissionMessageFormat.text(message.reason))
                    }

                    else -> {
                        throw AdmissionMessageException("bounded command kind missing")
                    }
                }
            require(wire.correlationId >= 0)
            BoundedCommandEnvelope(wire.correlationId, command)
        }

    private fun encodeAdmission(command: BoundedTradingCommand.Admit): BoundedOrderCommand {
        val token = command.token
        val intent = command.intent
        require((intent.timeInForce == TimeInForce.FOK) == command.allowLimitFok) { "FOK admission marker differs" }
        return BoundedOrderCommand
            .newBuilder()
            .setUserId(AdmissionMessageFormat.text(token.userId.value))
            .setChannel(token.channel)
            .setEpoch(token.epoch)
            .setSequence(token.sequence)
            .setMarketId(AdmissionMessageFormat.text(intent.marketId.value))
            .setConfigurationVersion(intent.expectedConfigurationVersion)
            .setSide(WireSide.valueOf(intent.side.name))
            .setOrderType(WireOrderType.valueOf(intent.orderType.name))
            .setTimeInForce(WireTimeInForce.valueOf(intent.timeInForce.name))
            .apply {
                intent.price?.let { price = it.value }
                intent.quantity?.let { quantity = it.value }
                intent.quoteBudget?.let { quoteBudget = it.value }
                intent.expiresAtEpochMillis?.let { expiresAtEpochMillis = it }
                intent.expectedMarketRevision?.let { expectedMarketRevision = it }
                intent.expectedMemberRevision?.let { expectedMemberRevision = it }
                if (command.allowLimitIoc) allowLimitIoc = true
                if (command.allowLimitFok) allowLimitFok = true
            }.build()
    }

    private fun decodeAdmission(message: BoundedOrderCommand): BoundedTradingCommand.Admit {
        AdmissionMessageFormat.verifyKnownFields(message)
        require(
            message.hasUserId() && message.hasChannel() && message.hasEpoch() && message.hasSequence() && message.hasMarketId() &&
                message.hasConfigurationVersion() && message.hasSide() && message.hasOrderType() && message.hasTimeInForce(),
        )
        val type = OrderType.valueOf(message.orderType.name)
        val side = Side.valueOf(message.side.name)
        requireOrderInputFields(
            type,
            side,
            message.hasPrice(),
            message.hasQuantity(),
            message.hasQuoteBudget(),
        )
        val timeInForce = TimeInForce.valueOf(message.timeInForce.name)
        require((timeInForce == TimeInForce.FOK) == message.allowLimitFok) { "FOK admission marker differs" }
        return BoundedTradingCommand.Admit(
            RequestToken(UserId(AdmissionMessageFormat.text(message.userId)), message.channel, message.epoch, message.sequence),
            OrderIntent(
                MarketId(AdmissionMessageFormat.text(message.marketId)),
                message.configurationVersion,
                side,
                type,
                timeInForce,
                if (message.hasPrice()) Price(message.price) else null,
                if (message.hasQuantity()) Quantity(message.quantity) else null,
                if (message.hasQuoteBudget()) Amount(message.quoteBudget) else null,
                if (message.hasExpiresAtEpochMillis()) message.expiresAtEpochMillis else null,
                if (message.hasExpectedMarketRevision()) message.expectedMarketRevision else null,
                if (message.hasExpectedMemberRevision()) message.expectedMemberRevision else null,
            ),
            allowLimitIoc = message.allowLimitIoc,
            allowLimitFok = message.allowLimitFok,
        )
    }

    private fun encodeExecution(command: BoundedTradingCommand.Execution): BoundedExecute {
        val execution = command.command
        return BoundedExecute
            .newBuilder()
            .setLineageHigh(execution.lineage.high)
            .setLineageLow(execution.lineage.low)
            .setMarketId(
                AdmissionMessageFormat.text(execution.marketId.value),
            ).setMarketSequence(execution.marketAdmissionSequence)
            .setAdmissionSequence(execution.admissionSequence)
            .build()
    }

    private fun decodeExecution(message: BoundedExecute): BoundedTradingCommand.Execution {
        AdmissionMessageFormat.verifyKnownFields(message)
        require(
            message.hasLineageHigh() && message.hasLineageLow() && message.hasMarketId() && message.hasMarketSequence() &&
                message.hasAdmissionSequence(),
        )
        return BoundedTradingCommand.Execution(
            ExecuteAdmission(
                ClusterLineage(message.lineageHigh, message.lineageLow),
                MarketId(AdmissionMessageFormat.text(message.marketId)),
                message.marketSequence,
                message.admissionSequence,
            ),
        )
    }

    private fun encodeFunding(command: BoundedTradingCommand.Funding): DevelopmentBalanceCommand {
        val funding = command.command
        return DevelopmentBalanceCommand
            .newBuilder()
            .setPreparationId(AdmissionMessageFormat.text(funding.opening.preparationId))
            .setUserId(AdmissionMessageFormat.text(funding.opening.userId.value))
            .setAssetId(AdmissionMessageFormat.text(funding.opening.assetId.value))
            .setAmount(funding.opening.amount.value)
            .setLedgerTransactionId(AdmissionMessageFormat.text(funding.ledgerTransactionId))
            .setOccurredAtEpochSecond(funding.occurredAt.epochSecond)
            .setOccurredAtNano(funding.occurredAt.nano)
            .build()
    }

    private fun decodeFunding(message: DevelopmentBalanceCommand): BoundedTradingCommand.Funding {
        AdmissionMessageFormat.verifyKnownFields(message)
        require(
            message.hasPreparationId() && message.hasUserId() && message.hasAssetId() && message.hasAmount() &&
                message.hasLedgerTransactionId() &&
                message.hasOccurredAtEpochSecond() &&
                message.hasOccurredAtNano(),
        )
        require(message.occurredAtNano in 0..999_999_999)
        return BoundedTradingCommand.Funding(
            DevelopmentBalanceCommandPayload(
                OpeningBalance(
                    AdmissionMessageFormat.text(message.preparationId),
                    UserId(AdmissionMessageFormat.text(message.userId)),
                    AssetId(AdmissionMessageFormat.text(message.assetId)),
                    Amount(message.amount),
                ),
                AdmissionMessageFormat.text(message.ledgerTransactionId),
                Instant.ofEpochSecond(message.occurredAtEpochSecond, message.occurredAtNano.toLong()),
            ),
        )
    }
}
