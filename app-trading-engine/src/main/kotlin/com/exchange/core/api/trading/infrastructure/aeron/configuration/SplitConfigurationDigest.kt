package com.exchange.core.api.trading.infrastructure.aeron.configuration

import com.exchange.core.api.trading.infrastructure.codec.SplitBatchCompression
import com.exchange.core.api.trading.infrastructure.codec.result.SplitResultDeliveryCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsRoleSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.matching.MatchingRoleSnapshotCodec
import com.exchange.core.trading.protocol.MatchingIntakeConfiguration
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

internal class SplitConfigurationDigest(
    private val configuration: SplitTradingConfiguration,
) {
    fun orders(): String = sha256(orderDeliveryConfigurationBytes())

    fun results(topologySha256: String): String = sha256(resultDeliveryConfigurationBytes(topologySha256))

    /** 프로토콜, 두 역할의 구성, 수신 한도, 주문 전달 한도 순서를 기존 지문과 같게 유지한다. */
    private fun orderDeliveryConfigurationBytes(): ByteArray {
        val multipleOwners = configuration.matchingDeclarations.size > 1
        val matchingConfigurations =
            if (multipleOwners) {
                configuration.matchingDeclarations.map { declaration ->
                    MatchingIntakeConfiguration(
                        configuration.topology,
                        declaration,
                        configuration.matchingLimitsByLineage.getValue(declaration.lineage),
                        configuration.inputContractVersion,
                        configuration.queryRetention,
                        configuration.archiveQueryEnabled,
                    )
                }
            } else {
                listOf(configuration.matchingConfiguration)
            }
        val roleConfigurations =
            listOf(FundsRoleSnapshotCodec().configurationBytes(configuration.dispatchConfiguration)) +
                matchingConfigurations.map { MatchingRoleSnapshotCodec().configurationBytes(it) }
        return encodeConfiguration { out ->
            val prefix = if (multipleOwners) "split-multi-order-delivery" else "split-order-delivery"
            out.writeUTF(
                "$prefix-v${configuration.inputContractVersion};schema=88;version=${configuration.inputContractVersion};frame=32768;session-limit=16",
            )
            if (multipleOwners) out.writeInt(configuration.matchingDeclarations.size)
            for (part in roleConfigurations) {
                out.writeInt(part.size)
                out.write(part)
            }
            out.writeInt(configuration.resultLimits.maxResultEvents)
            out.writeLong(configuration.resultLimits.maxSingleResultBytes)
            out.writeInt(configuration.resultLimits.maxReceiptEntries)
            out.writeLong(configuration.resultLimits.maxReceiptBytes)
            out.writeInt(configuration.resultLimits.maxMarketReceiptEntries)
            out.writeLong(configuration.resultLimits.maxMarketReceiptBytes)
            writeOrderDeliveryLimits(out)
            if (configuration.archiveQueryEnabled) out.writeUTF("archive-query-v1")
            if (configuration.dispatchBatchCompressionEnabled) out.writeUTF("compressed-dispatch-batch-v1")
            if (configuration.compactMarketBatchesEnabled) out.writeUTF("market-transport-batches-v1")
            if (configuration.compactLimitDispatchEnabled) out.writeUTF("limit-gtc-dispatch-batch-v1")
            if (configuration.compactGtcAdmission64Enabled) out.writeUTF("compact-gtc-admission-64-v1;version=0x5402")
            if (configuration.compactResultBatchEnabled) out.writeUTF("limit-ioc-admission-batch-v1")
            if (configuration.inputContractVersion == 2) out.writeUTF("limit-fok-admission-batch-v1")
            configuration.policyPublicKey?.let { out.writeUTF("trading-policy-v1:$it") }
        }
    }

    /** 기존 주문 지문에 결과 프로토콜과 별도 전달 한도를 묶어 결과 모드 지문을 만든다. */
    private fun resultDeliveryConfigurationBytes(topologySha256: String): ByteArray =
        encodeConfiguration { out ->
            val prefix = if (configuration.matchingDeclarations.size > 1) "split-multi-result-delivery" else "split-result-delivery"
            out.writeUTF(
                "$prefix-v${configuration.inputContractVersion};schema=89;version=${configuration.inputContractVersion};header=12;session-limit=16",
            )
            out.writeUTF(topologySha256)
            out.writeInt(SplitResultDeliveryCodec.MAX_MESSAGE_BYTES)
            writeResultDeliveryLimits(out)
            if (configuration.recoveryLedgerConfigured) out.writeUTF("funds-recovery-ledger-v1")
            if (configuration.resultBatchCompressionEnabled) out.writeUTF(SplitBatchCompression.WIRE_CAPABILITY)
            if (configuration.compactResultBatchEnabled) out.writeUTF("compact-result-batch-v3;limit-fok=16,17")
            if (configuration.compactGtcResult32Enabled) out.writeUTF("compact-result-gtc-32-v1;flags=20,21")
        }

    private fun writeOrderDeliveryLimits(out: DataOutputStream) =
        with(configuration.deliveryLimits) {
            out.writeInt(maxReadEntries)
            out.writeLong(maxReadBytes)
            out.writeInt(maxInFlightEntries)
            out.writeLong(maxInFlightBytes)
            out.writeInt(ackBatchSize)
            out.writeLong(ackDelayNs)
            out.writeLong(attemptTimeoutNs)
            out.writeLong(reconnectDelayNs)
            out.writeLong(busyMinDelayNs)
            out.writeLong(busyMaxDelayNs)
            out.writeLong(keepAliveNs)
            out.writeLong(shutdownTimeoutMs)
        }

    private fun writeResultDeliveryLimits(out: DataOutputStream) =
        with(configuration.resultDeliveryLimits) {
            out.writeInt(maxReadEntries)
            out.writeLong(maxReadBytes)
            out.writeInt(maxInFlightEntries)
            out.writeLong(maxInFlightBytes)
            out.writeInt(ackBatchSize)
            out.writeLong(ackDelayNs)
            out.writeLong(attemptTimeoutNs)
            out.writeLong(reconnectDelayNs)
            out.writeLong(busyMinDelayNs)
            out.writeLong(busyMaxDelayNs)
            out.writeLong(keepAliveNs)
            out.writeLong(shutdownTimeoutMs)
        }

    private fun encodeConfiguration(write: (DataOutputStream) -> Unit): ByteArray =
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { out -> write(out) }
            bytes.toByteArray()
        }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
