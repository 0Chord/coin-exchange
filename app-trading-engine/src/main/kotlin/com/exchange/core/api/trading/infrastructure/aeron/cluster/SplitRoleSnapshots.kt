package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.snapshot.AeronSnapshotInput
import com.exchange.core.api.trading.infrastructure.aeron.snapshot.AeronSnapshotOutput
import com.exchange.core.api.trading.infrastructure.history.snapshot.funds.FundsRoleSnapshotCodec
import com.exchange.core.api.trading.infrastructure.history.snapshot.matching.MatchingRoleSnapshotCodec
import com.exchange.core.trading.request.topology.TradingServiceRole
import io.aeron.ExclusivePublication
import io.aeron.Image
import java.io.BufferedInputStream
import java.io.DataInputStream

internal class SplitRoleSnapshots(
    private val node: SplitTradingSession,
) {
    fun restore(snapshotImage: Image) {
        val source = AeronSnapshotInput(snapshotImage, node.cluster)
        val input =
            if (node.configurationHistory.size == 1 && node.configuration.policyPublicKey == null) {
                source
            } else {
                BufferedInputStream(source).also { buffered ->
                    val savedConfiguration =
                        node.expansions.read(
                            buffered,
                            node.configuration,
                            node.role,
                            node.appliedLogPosition,
                        ) ?: snapshotConfiguration(buffered)
                    if (savedConfiguration !== node.configuration) {
                        node.useConfiguration(
                            savedConfiguration,
                            node.newFunds(savedConfiguration),
                            node.newMatching(savedConfiguration),
                        )
                    }
                }
            }
        when (node.role) {
            TradingServiceRole.FUNDS -> {
                val state =
                    FundsRoleSnapshotCodec().read(
                        input,
                        node.configuration.dispatchConfiguration,
                        node.appliedLogPosition,
                        node.configuration.resultLimits,
                    )
                val owner = checkNotNull(node.funds)
                owner.restoreFundsRecoveryState(state, node.configuration.settlementCalculator())
                owner.sealedPolicyChange()?.let { node.preparedConfiguration = PolicyExpansion.next(node.configuration, it) }
            }

            TradingServiceRole.MATCHING -> {
                val state = MatchingRoleSnapshotCodec().read(input, node.configuration.matchingConfiguration, node.appliedLogPosition)
                checkNotNull(node.matching).restore(state)
            }

            TradingServiceRole.INTEGRATED -> {
                error("split role required")
            }
        }
    }

    fun save(snapshotPublication: ExclusivePublication) {
        val output = AeronSnapshotOutput(snapshotPublication, node.cluster)
        node.expansions.write(output)
        when (node.role) {
            TradingServiceRole.FUNDS -> {
                FundsRoleSnapshotCodec().write(
                    checkNotNull(node.funds).fundsRecoveryState(),
                    node.cluster.logPosition(),
                    output,
                )
            }

            TradingServiceRole.MATCHING -> {
                MatchingRoleSnapshotCodec().write(
                    checkNotNull(node.matching).recoveryState(),
                    node.cluster.logPosition(),
                    output,
                )
            }

            TradingServiceRole.INTEGRATED -> {
                error("split role required")
            }
        }
        output.flush()
    }

    private fun snapshotConfiguration(input: BufferedInputStream): SplitTradingConfiguration {
        val maxConfigurationBytes = 256 * 1_024
        input.mark(maxConfigurationBytes + 20)
        val prefix = DataInputStream(input)
        prefix.readInt()
        prefix.readInt()
        prefix.readLong()
        val length = prefix.readInt()
        require(length in 1..maxConfigurationBytes) { "분리 스냅샷 구성 길이가 올바르지 않습니다" }
        val configured = ByteArray(length).also(prefix::readFully)
        input.reset()
        return node.configurationHistory.singleOrNull { candidate ->
            val expected =
                when (node.role) {
                    TradingServiceRole.FUNDS -> FundsRoleSnapshotCodec().configurationBytes(candidate.dispatchConfiguration)
                    TradingServiceRole.MATCHING -> MatchingRoleSnapshotCodec().configurationBytes(candidate.matchingConfiguration)
                    TradingServiceRole.INTEGRATED -> error("split role required")
                }
            configured.contentEquals(expected)
        } ?: error("분리 스냅샷과 일치하는 마켓 구성 이력이 없습니다")
    }
}
