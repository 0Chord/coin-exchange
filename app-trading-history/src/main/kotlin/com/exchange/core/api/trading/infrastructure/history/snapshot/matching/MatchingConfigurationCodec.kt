package com.exchange.core.api.trading.infrastructure.history.snapshot.matching

import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.QueryFactsSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotLimitOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.TradingManifestCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.matching.MatchingRoleSnapshotCodec.Companion.MAX_CONFIGURATION_BYTES
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import java.io.ByteArrayOutputStream

internal object MatchingConfigurationCodec {
    /** 기존 지문을 보존하고 새 계약만 입력 버전과 묶는다. */
    fun encode(configuration: MatchingIntakeConfiguration): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            SnapshotOutput(SnapshotLimitOutput(bytes, MAX_CONFIGURATION_BYTES.toLong(), "matching")).use { output ->
                output.blob(TradingManifestCodec.encode(configuration.manifest), BoundedTradingStateCodec.MAX_MANIFEST_BYTES)
                output.writeInt(configuration.assignments.size)
                for (assignment in configuration.assignments.sortedBy { it.marketId.value }) {
                    output.text(assignment.marketId.value)
                    output.writeLong(assignment.matchingLineage.high)
                    output.writeLong(assignment.matchingLineage.low)
                    output.writeLong(assignment.ownershipEpoch)
                }
                val declaration = configuration.declaration
                output.writeInt(declaration.serviceRole.ordinal)
                output.writeLong(declaration.lineage.high)
                output.writeLong(declaration.lineage.low)
                output.writeLong(declaration.configurationVersion)
                output.writeInt(declaration.markets.size)
                for (context in declaration.markets) {
                    output.text(context.market.marketId.value)
                    output.writeLong(declaration.ownershipEpochs.getValue(context.market.marketId))
                }
                val limits = configuration.limits
                output.writeInt(limits.maxResultEntries)
                output.writeLong(limits.maxResultBytes)
                output.writeInt(limits.maxActiveOrders)
                output.writeLong(limits.maxActiveBytes)
                output.writeLong(limits.maxSingleResultBytes)
                output.writeInt(limits.maxResultEvents)
                output.writeInt(limits.maxCandidateEvents)
                output.writeInt(limits.marketLimits.size)
                for ((market, limit) in limits.marketLimits.entries.sortedBy { it.key.value }) {
                    output.text(market.value)
                    output.writeInt(limit.maxResultEntries)
                    output.writeLong(limit.maxResultBytes)
                    output.writeInt(limit.maxActiveOrders)
                    output.writeLong(limit.maxActiveBytes)
                }
                if (configuration.inputContractVersion == 2) output.writeInt(configuration.inputContractVersion)
                configuration.queryRetention?.let { QueryFactsSnapshotCodec.writeConfiguration(output, it) }
                if (configuration.archiveQueryEnabled) output.text("archive-query-v1")
            }
            bytes.toByteArray()
        }
}
