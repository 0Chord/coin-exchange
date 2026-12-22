package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageException
import com.exchange.core.api.trading.infrastructure.codec.AdmissionMessageFormat
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedCommandMapper
import com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCommand
import com.exchange.core.api.trading.infrastructure.codec.dispatch.DispatchMapper
import com.exchange.core.api.trading.infrastructure.codec.dispatch.OrderWireChecks
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitCancelIntent
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDeliveryCommand
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitDispatchBatch
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitMarketActivation
import com.exchange.core.api.trading.infrastructure.codec.generated.SplitPolicyCommand
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMMAND_KIND
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.COMPRESSED_BATCH_VERSION
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.HEADER_BYTES
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec.Companion.MAX_BATCH_ENTRIES
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch
import com.exchange.core.trading.request.CancelIntent
import com.google.protobuf.ByteString
import com.exchange.core.api.trading.infrastructure.codec.generated.BoundedTradingCommand as WireControl

internal class OrderCommandCodec(
    private val inputContractVersion: Int,
    private val frame: OrderDeliveryFrame,
    private val fields: DispatchMapper,
) {
    fun encode(
        correlationId: Long,
        command: SplitOrderDeliveryCommand,
    ): ByteArray {
        require(correlationId >= 0) { "negative split correlation" }
        val builder = SplitDeliveryCommand.newBuilder().setCorrelationId(correlationId)
        when (command) {
            SplitOrderDeliveryCommand.DescribePeer -> {
                builder.describePeer = true
            }

            is SplitOrderDeliveryCommand.InitializeRole -> {
                builder.initializeTopologySha256 = OrderWireChecks.fingerprint(command.topologySha256)
            }

            is SplitOrderDeliveryCommand.ApplyPolicy -> {
                require(inputContractVersion == 2 && command.signature.size == PolicySignature.SIGNATURE_BYTES)
                builder.applyPolicy =
                    SplitPolicyCommand
                        .newBuilder()
                        .setFrame(ByteString.copyFrom(PolicyCodec.encodeFrame(command.frame)))
                        .setSignature(ByteString.copyFrom(command.signature))
                        .build()
            }

            is SplitOrderDeliveryCommand.ActivateMarkets -> {
                require(inputContractVersion == 2)
                builder.activateMarkets =
                    SplitMarketActivation
                        .newBuilder()
                        .setPreviousTopologySha256(OrderWireChecks.fingerprint(command.previousTopologySha256))
                        .setNextTopologySha256(OrderWireChecks.fingerprint(command.nextTopologySha256))
                        .build()
            }

            is SplitOrderDeliveryCommand.Control -> {
                allowedControl(command.command)
                val wire = BoundedCommandMapper.toWire(correlationId, command.command)
                BoundedCommandMapper.fromWire(wire)
                if (inputContractVersion == 2) {
                    val bytes = wire.toByteArray()
                    frame.scanContractFields(bytes, 0, bytes.size, WireControl.getDescriptor())
                }
                if (inputContractVersion == 1) OrderWireChecks.known(wire)
                builder.control = wire
            }

            is SplitOrderDeliveryCommand.ControlBatch -> {
                error("common admission batch was encoded separately")
            }

            is SplitOrderDeliveryCommand.Apply -> {
                builder.apply = fields.dispatch(command.input)
            }

            is SplitOrderDeliveryCommand.ApplyBatch -> {
                requireDispatchBatch(command.inputs)
                builder.applyBatch = SplitDispatchBatch.newBuilder().addAllEntries(command.inputs.map(fields::dispatch)).build()
            }

            is SplitOrderDeliveryCommand.RecordAck -> {
                builder.recordAck = fields.ack(command.ack)
            }

            is SplitOrderDeliveryCommand.Cancel -> {
                require(inputContractVersion == 2) { "cancellation requires wire contract 2" }
                builder.cancel =
                    SplitCancelCommand
                        .newBuilder()
                        .setToken(fields.token(command.token))
                        .setIntent(
                            SplitCancelIntent
                                .newBuilder()
                                .setMarketId(OrderWireChecks.text(command.intent.marketId.value))
                                .setTargetOrderId(OrderWireChecks.text(command.intent.targetOrderId.value))
                                .setExpectedConfigurationVersion(command.intent.expectedConfigurationVersion),
                        ).build()
            }
        }
        return frame.frame(COMMAND_KIND, builder.build())
    }

    fun decode(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        compressed: Boolean = false,
    ): SplitOrderDeliveryEnvelope =
        AdmissionMessageFormat.readValues {
            val version = if (compressed) COMPRESSED_BATCH_VERSION else inputContractVersion
            frame.validate(bytes, offset, length, COMMAND_KIND, version)
            val bodyOffset = offset + HEADER_BYTES
            val bodyLength = length - HEADER_BYTES
            val wire =
                if (compressed) {
                    frame.readCompressedDispatchBatch(bytes, bodyOffset, bodyLength)
                } else {
                    frame.readCommandBody(bytes, bodyOffset, bodyLength)
                }
            if (inputContractVersion == 1) OrderWireChecks.known(wire)
            require(wire.hasCorrelationId() && wire.correlationId >= 0) { "missing or negative split correlation" }
            val command =
                when (wire.bodyCase) {
                    SplitDeliveryCommand.BodyCase.DESCRIBE_PEER -> {
                        require(wire.describePeer)
                        SplitOrderDeliveryCommand.DescribePeer
                    }

                    SplitDeliveryCommand.BodyCase.INITIALIZE_TOPOLOGY_SHA256 -> {
                        SplitOrderDeliveryCommand.InitializeRole(OrderWireChecks.fingerprint(wire.initializeTopologySha256))
                    }

                    SplitDeliveryCommand.BodyCase.APPLY_POLICY -> {
                        val policy = wire.applyPolicy
                        require(inputContractVersion == 2 && policy.signature.size() == PolicySignature.SIGNATURE_BYTES)
                        SplitOrderDeliveryCommand.ApplyPolicy(
                            PolicyCodec.decodeFrame(policy.frame.toByteArray()),
                            policy.signature.toByteArray(),
                        )
                    }

                    SplitDeliveryCommand.BodyCase.ACTIVATE_MARKETS -> {
                        require(inputContractVersion == 2)
                        OrderWireChecks.complete(wire.activateMarkets)
                        SplitOrderDeliveryCommand.ActivateMarkets(
                            OrderWireChecks.fingerprint(wire.activateMarkets.previousTopologySha256),
                            OrderWireChecks.fingerprint(wire.activateMarkets.nextTopologySha256),
                        )
                    }

                    SplitDeliveryCommand.BodyCase.CONTROL -> {
                        val control = BoundedCommandMapper.fromWire(wire.control)
                        require(control.correlationId == wire.correlationId) { "nested control correlation differs" }
                        allowedControl(control.command)
                        SplitOrderDeliveryCommand.Control(control.command)
                    }

                    SplitDeliveryCommand.BodyCase.APPLY -> {
                        SplitOrderDeliveryCommand.Apply(fields.dispatch(wire.apply))
                    }

                    SplitDeliveryCommand.BodyCase.APPLY_BATCH -> {
                        val inputs = wire.applyBatch.entriesList.map(fields::dispatch)
                        requireDispatchBatch(inputs)
                        SplitOrderDeliveryCommand.ApplyBatch(inputs)
                    }

                    SplitDeliveryCommand.BodyCase.RECORD_ACK -> {
                        SplitOrderDeliveryCommand.RecordAck(fields.ack(wire.recordAck))
                    }

                    SplitDeliveryCommand.BodyCase.CANCEL -> {
                        require(inputContractVersion == 2)
                        OrderWireChecks.complete(wire.cancel)
                        OrderWireChecks.complete(wire.cancel.intent)
                        SplitOrderDeliveryCommand.Cancel(
                            fields.token(wire.cancel.token),
                            CancelIntent(
                                MarketId(OrderWireChecks.text(wire.cancel.intent.marketId)),
                                OrderId(OrderWireChecks.text(wire.cancel.intent.targetOrderId)),
                                wire.cancel.intent.expectedConfigurationVersion,
                            ),
                        )
                    }

                    else -> {
                        throw AdmissionMessageException("split command body missing")
                    }
                }
            SplitOrderDeliveryEnvelope(wire.correlationId, command)
        }

    private fun requireDispatchBatch(inputs: List<FundsOrderDispatch>) {
        require(inputContractVersion == 2 && inputs.size in 2..MAX_BATCH_ENTRIES) { "invalid dispatch batch count or contract" }
        val first = inputs.first()
        for (index in 1 until inputs.size) requireNextDispatch(first, inputs[index - 1], inputs[index])
    }

    fun requireNextDispatch(
        first: FundsOrderDispatch,
        previous: FundsOrderDispatch,
        next: FundsOrderDispatch,
    ) {
        require(next.stream == first.stream && OrderWireChecks.sameStreamMarket(first.context, next.context)) {
            "dispatch batch stream or context differs"
        }
        require(next.dispatchSequence - 1 == previous.dispatchSequence) { "dispatch batch sequence is not continuous" }
    }

    private fun allowedControl(command: BoundedTradingCommand) {
        require(command !is BoundedTradingCommand.Execution && command !is BoundedTradingCommand.Quarantine) {
            "integrated execution and quarantine cannot enter split wire"
        }
        when (command) {
            is BoundedTradingCommand.Admit -> {
                require(command.intent.expectedMarketRevision == null || inputContractVersion == 2)
                require(!command.allowLimitFok || inputContractVersion == 2) { "FOK requires split input contract 2" }
                require(command.intent.timeInForce != TimeInForce.GTD || inputContractVersion == 2) {
                    "GTD requires split input contract 2"
                }
            }

            is BoundedTradingCommand.Acknowledge -> {
                OrderWireChecks.text(command.userId.value)
                require(command.channel >= 0 && command.epoch > 0 && command.through >= 0)
            }

            is BoundedTradingCommand.Rotate -> {
                OrderWireChecks.text(command.userId.value)
                require(command.channel >= 0 && command.expectedEpoch >= 0)
            }

            else -> {
                Unit
            }
        }
    }
}
