package com.exchange.core.api.trading.infrastructure.history.snapshot.funds

import com.exchange.core.api.trading.infrastructure.history.snapshot.BoundedTradingStateCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.QueryFactsSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotLimitOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.SnapshotOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.TradingManifestCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsRoleSnapshotCodec.Companion.MAX_CONFIGURATION_BYTES
import com.exchange.core.trading.protocol.dispatch.FundsDispatchConfiguration
import java.io.ByteArrayOutputStream

internal object FundsConfigurationCodec {
    /** 기존 설정의 지문을 유지하도록 새 계약에만 버전을 포함한다. */
    fun encode(configuration: FundsDispatchConfiguration): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            SnapshotOutput(SnapshotLimitOutput(bytes, MAX_CONFIGURATION_BYTES.toLong(), "funds")).use { output ->
                output.blob(TradingManifestCodec.encode(configuration.manifest), BoundedTradingStateCodec.MAX_MANIFEST_BYTES)
                output.writeInt(configuration.assignments.size)
                for (assignment in configuration.assignments.sortedBy { it.marketId.value }) {
                    output.text(assignment.marketId.value)
                    output.writeLong(assignment.matchingLineage.high)
                    output.writeLong(assignment.matchingLineage.low)
                    output.writeLong(assignment.ownershipEpoch)
                }
                val limits = configuration.limits
                output.writeInt(limits.maxDispatchEntries)
                output.writeLong(limits.maxDispatchBytes)
                output.writeInt(limits.maxActiveOrders)
                output.writeLong(limits.maxActiveBytes)
                output.writeInt(limits.marketLimits.size)
                for ((market, limit) in limits.marketLimits.entries.sortedBy { it.key.value }) {
                    output.text(market.value)
                    output.writeInt(limit.maxDispatchEntries)
                    output.writeLong(limit.maxDispatchBytes)
                    output.writeInt(limit.maxActiveOrders)
                    output.writeLong(limit.maxActiveBytes)
                }
                if (configuration.inputContractVersion == 2) output.writeInt(configuration.inputContractVersion)
                configuration.queryRetention?.let { QueryFactsSnapshotCodec.writeConfiguration(output, it) }
            }
            bytes.toByteArray()
        }
}
