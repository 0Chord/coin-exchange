package com.exchange.core.api.trading.infrastructure.codec.query

import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.COMMAND
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec.Companion.RECOVERY_VERSION

internal object QueryCommandCodec {
    fun encode(
        correlation: Long,
        command: OrderQuerySourceCommand,
    ): ByteArray {
        val version = if (command is OrderQuerySourceCommand.DescribeRecovery) RECOVERY_VERSION else 1
        return QuerySourceFrame.frame(COMMAND, version) {
            require(correlation > 0)
            writeLong(correlation)
            when (command) {
                OrderQuerySourceCommand.Describe -> {
                    writeByte(0)
                }

                is OrderQuerySourceCommand.Read -> {
                    require(command.from > 0)
                    writeByte(1)
                    text(command.consumerId)
                    market(command.market)
                    writeLong(command.from)
                }

                is OrderQuerySourceCommand.Acknowledge -> {
                    require(command.through >= 0)
                    writeByte(2)
                    text(command.consumerId)
                    market(command.market)
                    writeLong(command.through)
                }

                is OrderQuerySourceCommand.ReadSettlements -> {
                    require(command.fromSequence > 0)
                    writeByte(3)
                    text(command.consumerId)
                    text(command.market)
                    writeLong(command.fromSequence)
                }

                is OrderQuerySourceCommand.AcknowledgeSettlements -> {
                    require(command.through >= 0)
                    writeByte(4)
                    text(command.consumerId)
                    text(command.market)
                    writeLong(command.through)
                }

                is OrderQuerySourceCommand.ReadLedger -> {
                    require(command.sequence > 0)
                    writeByte(5)
                    text(command.consumerId)
                    writeLong(command.sequence)
                }

                is OrderQuerySourceCommand.AckLedger -> {
                    require(command.through >= 0)
                    writeByte(6)
                    text(command.consumerId)
                    writeLong(command.through)
                }

                is OrderQuerySourceCommand.DescribeRecovery -> {
                    require(command.offset >= 0)
                    writeByte(7)
                    text(command.consumerId)
                    writeInt(command.offset)
                }
            }
        }
    }

    fun decode(bytes: ByteArray): OrderQuerySourceEnvelope {
        require(bytes.size >= 4)
        val version = bytes[2].toInt()
        require(version == 1 || version == RECOVERY_VERSION)
        return QuerySourceFrame.read(bytes, COMMAND, version) {
            val correlation = readLong()
            require(correlation > 0)
            val command =
                when (readUnsignedByte()) {
                    0 -> {
                        OrderQuerySourceCommand.Describe
                    }

                    1 -> {
                        val consumerId = text()
                        val market = market()
                        val from = readLong()
                        require(from > 0)
                        OrderQuerySourceCommand.Read(consumerId = consumerId, market = market, from = from)
                    }

                    2 -> {
                        val consumerId = text()
                        val market = market()
                        val through = readLong()
                        require(through >= 0)
                        OrderQuerySourceCommand.Acknowledge(consumerId = consumerId, market = market, through = through)
                    }

                    3 -> {
                        val consumerId = text()
                        val market = text()
                        val fromSequence = readLong()
                        require(fromSequence > 0)
                        OrderQuerySourceCommand.ReadSettlements(consumerId, market, fromSequence)
                    }

                    4 -> {
                        val consumerId = text()
                        val market = text()
                        val through = readLong()
                        require(through >= 0)
                        OrderQuerySourceCommand.AcknowledgeSettlements(consumerId, market, through)
                    }

                    5 -> {
                        val consumerId = text()
                        val sequence = readLong()
                        require(sequence > 0)
                        OrderQuerySourceCommand.ReadLedger(consumerId, sequence)
                    }

                    6 -> {
                        val consumerId = text()
                        val through = readLong()
                        require(through >= 0)
                        OrderQuerySourceCommand.AckLedger(consumerId, through)
                    }

                    7 -> {
                        val consumerId = text()
                        val offset = readInt()
                        require(offset >= 0)
                        OrderQuerySourceCommand.DescribeRecovery(consumerId, offset)
                    }

                    else -> {
                        throw IllegalArgumentException("unknown query command")
                    }
                }
            require((command is OrderQuerySourceCommand.DescribeRecovery) == (version == RECOVERY_VERSION))
            OrderQuerySourceEnvelope(correlation, command)
        }
    }
}
