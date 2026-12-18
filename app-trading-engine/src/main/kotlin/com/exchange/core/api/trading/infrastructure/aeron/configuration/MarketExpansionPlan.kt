package com.exchange.core.api.trading.infrastructure.aeron.configuration

import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.request.topology.ClusterLineage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** 서명된 구성 전환 증명. 각 매칭 그룹이 동일한 전환을 기록한 위치를 자금 확정 명령에 포함한다. */
internal class MarketExpansionPlan(
    val parent: String,
    val target: String,
    val policyVersion: Long,
    val additions: List<MarketAddition>,
    val proofs: Map<ClusterLineage, Long>,
) {
    fun encode(): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { out ->
            out.writeInt(FORMAT)
            out.writeUTF(parent)
            out.writeUTF(target)
            out.writeLong(policyVersion)
            out.writeInt(additions.size)
            for (addition in additions) addition.write(out)
            out.writeInt(proofs.size)
            for ((owner, position) in proofs.toSortedMap(compareBy({ it.high }, { it.low }))) {
                out.writeLong(owner.high)
                out.writeLong(owner.low)
                out.writeLong(position)
            }
        }
        return output.toByteArray().also { require(it.size <= PolicyFrame.PART_BYTES) }
    }

    fun requireCommitCapacity(configuration: SplitTradingConfiguration) {
        require(proofs.isEmpty())
        val positions = configuration.matchingLimitsByLineage.size
        require(positions in 1..MAX_OWNERS)
        require(encode().size + positions * PROOF_BYTES <= PolicyFrame.PART_BYTES)
    }

    fun validateProofs(configuration: SplitTradingConfiguration) {
        require(proofs.keys == configuration.matchingLimitsByLineage.keys && proofs.values.all { it > 0 })
    }

    fun build(previous: SplitTradingConfiguration): SplitTradingConfiguration {
        require(previous.resultTopologySha256 == parent && policyVersion > 0)
        val next = ExpandedTradingConfiguration(previous, additions).build()
        require(next.resultTopologySha256 == target)
        return next
    }

    companion object {
        private const val FORMAT = 0x45585001
        private const val MAX_OWNERS = 2
        private const val PROOF_BYTES = 3 * Long.SIZE_BYTES

        fun decode(bytes: ByteArray): MarketExpansionPlan {
            require(bytes.size in 1..PolicyFrame.PART_BYTES)
            try {
                val input = DataInputStream(ByteArrayInputStream(bytes))
                require(input.readInt() == FORMAT)
                val parent = input.readUTF()
                val target = input.readUTF()
                val version = input.readLong()
                val additions = List(input.readInt().also { require(it in 1..128) }) { MarketAddition.read(input) }
                val proofs =
                    buildMap {
                        repeat(input.readInt().also { require(it in 0..MAX_OWNERS) }) {
                            val owner = ClusterLineage(input.readLong(), input.readLong())
                            require(put(owner, input.readLong()) == null)
                        }
                    }
                val plan = MarketExpansionPlan(parent, target, version, additions, proofs)
                require(plan.encode().contentEquals(bytes))
                return plan
            } catch (bad: IOException) {
                throw IllegalArgumentException("malformed market extension", bad)
            }
        }
    }
}
