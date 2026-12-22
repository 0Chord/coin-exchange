package com.exchange.core.api.trading.infrastructure.history.snapshot

import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.UserId
import com.exchange.core.trading.request.CancelIntent
import com.exchange.core.trading.request.inbox.TradingCancelInboxEntrySnapshot
import com.exchange.core.trading.request.inbox.TradingInboxChannelSnapshot
import com.exchange.core.trading.request.inbox.TradingInboxEntrySnapshot
import com.exchange.core.trading.request.inbox.TradingInboxSnapshot
import com.exchange.core.trading.request.topology.TradingResourceLimits

internal object InboxSnapshotCodec {
    fun write(
        out: SnapshotOutput,
        inbox: TradingInboxSnapshot,
        version: Int,
    ) {
        out.rows(inbox.channels) { c ->
            out.text(c.userId.value)
            out.writeInt(c.channel)
            out.writeLong(c.epoch)
            out.writeLong(c.retiredThrough)
            out.writeLong(c.processedThrough)
            out.rows(c.entries) { e ->
                out.writeLong(e.sequence)
                SnapshotOrderCodec.writeIntent(out, e.intent, version)
                SnapshotOrderCodec.writeReceipt(out, e.receipt, version)
                if (version >= BoundedTradingStateCodec.POLICY_VERSION) {
                    SnapshotOrderCodec.writeAppliedContext(out, e.appliedContext)
                }
            }
            if (version >= 3) {
                out.rows(c.cancelEntries) { e ->
                    out.writeLong(e.sequence)
                    out.text(e.intent.marketId.value)
                    out.text(e.intent.targetOrderId.value)
                    out.writeLong(e.intent.expectedConfigurationVersion)
                    SnapshotOrderCodec.writeCancelReceipt(out, e.receipt)
                }
            }
        }
    }

    fun read(
        input: SnapshotInput,
        limits: TradingResourceLimits,
        version: Int,
    ): TradingInboxSnapshot {
        var entryCount = 0
        val channels =
            input.rows(limits.maxChannels) {
                val user = UserId(input.text())
                val channel = input.readInt()
                val epoch = input.readLong()
                val retired = input.readLong()
                val processed = input.readLong()
                val entries =
                    input.rows(minOf(limits.requestWindow, limits.maxInboxEntries - entryCount)) {
                        TradingInboxEntrySnapshot(
                            input.readLong(),
                            SnapshotOrderCodec.readIntent(input, version),
                            SnapshotOrderCodec.readReceipt(input, version),
                            SnapshotOrderCodec.readAppliedContext(input, version),
                        )
                    }
                entryCount = Math.addExact(entryCount, entries.size)
                val cancellations =
                    if (version >= 3) {
                        input.rows(minOf(limits.requestWindow - entries.size, limits.maxInboxEntries - entryCount)) {
                            TradingCancelInboxEntrySnapshot(
                                input.readLong(),
                                CancelIntent(MarketId(input.text()), OrderId(input.text()), input.readLong()),
                                SnapshotOrderCodec.readCancelReceipt(input),
                            )
                        }
                    } else {
                        emptyList()
                    }
                entryCount = Math.addExact(entryCount, cancellations.size)
                TradingInboxChannelSnapshot(user, channel, epoch, retired, processed, entries, cancellations)
            }
        return TradingInboxSnapshot(channels)
    }
}
