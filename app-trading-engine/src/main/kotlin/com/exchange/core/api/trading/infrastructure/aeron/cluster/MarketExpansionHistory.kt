package com.exchange.core.api.trading.infrastructure.aeron.cluster

import com.exchange.core.api.trading.infrastructure.aeron.configuration.ExpandedTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.configuration.MarketExpansionPlan
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.trading.policy.PolicyAction
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyOutcome
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.MessageDigest

/** 기동 설정부터 현재 구성까지의 서명된 추가분. 스냅샷 복원은 운영 DB에 의존하지 않는다. */
internal class MarketExpansionHistory {
    private val entries = mutableListOf<ByteArray>()
    private var latest: PolicyDecision? = null

    fun decided(frame: PolicyFrame): PolicyDecision? =
        latest?.takeIf { it.commandHash == frame.commandHash && it.changeId == frame.changeId && it.changeSeq == frame.changeSeq }

    fun record(
        command: SplitOrderDeliveryCommand.ApplyPolicy,
        position: Long,
        next: SplitTradingConfiguration,
        policyVersion: Long,
    ): PolicyDecision {
        val frame = command.frame
        require(position > (latest?.logPosition ?: 0L))
        require(frame.changeSeq > (latest?.changeSeq ?: 0L))
        require(policyVersion > (latest?.policyVersion ?: 0L))
        val bytes = PolicyCodec.encodeFrame(frame)
        val entry = ByteArrayOutputStream()
        DataOutputStream(entry).use {
            it.writeLong(position)
            it.writeInt(bytes.size)
            it.write(bytes)
            it.write(command.signature)
        }
        require(entries.sumOf { it.size } + entry.size() + 40 <= ExpandedTradingConfiguration.HISTORY_BYTES)
        entries.add(entry.toByteArray())
        return PolicyDecision(
            frame.changeSeq,
            frame.changeId,
            frame.commandHash,
            PolicyOutcome.APPLIED,
            position,
            next.topology.fundsManifest.configurationVersion,
            policyVersion,
        ).also { latest = it }
    }

    fun write(output: OutputStream) {
        if (entries.isEmpty()) return
        val body = ByteArrayOutputStream()
        entries.forEach(body::write)
        val bytes = body.toByteArray()
        DataOutputStream(output).run {
            writeInt(MAGIC)
            writeInt(bytes.size)
            write(bytes)
            write(MessageDigest.getInstance("SHA-256").digest(bytes))
        }
    }

    fun read(
        input: BufferedInputStream,
        start: SplitTradingConfiguration,
        role: TradingServiceRole,
        snapshotPosition: Long,
    ): SplitTradingConfiguration? {
        val source = DataInputStream(input)
        input.mark(4)
        if (source.readInt() != MAGIC) {
            input.reset()
            return null
        }
        val body = ByteArray(source.readInt().also { require(it in 1..ExpandedTradingConfiguration.HISTORY_BYTES) })
        source.readFully(body)
        require(MessageDigest.getInstance("SHA-256").digest(body).contentEquals(ByteArray(32).also(source::readFully)))
        val data = DataInputStream(ByteArrayInputStream(body))
        var current = start
        while (data.available() > 0) {
            val position = data.readLong()
            require(position in 1..snapshotPosition)
            val size = data.readInt()
            require(size in 1..PolicyCodec.MAX_FRAME_BYTES)
            val frame = PolicyCodec.decodeFrame(ByteArray(size).also(data::readFully))
            val signature = ByteArray(PolicySignature.SIGNATURE_BYTES).also(data::readFully)
            require(PolicySignature.verify(frame, signature, requireNotNull(current.policyPublicKey)))
            require(frame.lineage == PolicyTopology.lineage(current.fundsLineage))
            val plan = MarketExpansionPlan.decode(frame.payload)
            if (role == TradingServiceRole.FUNDS) {
                require(frame.action == PolicyAction.COMMIT_MARKETS)
                plan.validateProofs(current)
            } else {
                require(frame.action == PolicyAction.INSTALL_MARKETS && plan.proofs.isEmpty())
            }
            current = plan.build(current)
            record(SplitOrderDeliveryCommand.ApplyPolicy(frame, signature), position, current, plan.policyVersion)
        }
        return current
    }

    private companion object {
        const val MAGIC = 0x45584301
    }
}
