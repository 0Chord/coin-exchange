package com.exchange.core.trading.policy

import java.io.ByteArrayOutputStream
import java.util.Base64

internal class PolicyAssembly(
    private val header: PolicyPreparation,
) {
    private val parts = header.parts.toMutableList()
    var sealed: Boolean = header.sealed
        private set

    var locked: Boolean = header.locked
        private set

    fun lock() {
        check(sealed)
        locked = true
    }

    init {
        require(!locked || sealed)
        require(header.totalBytes in 1..PolicyCodec.MAX_CHANGE_BYTES)
        require(parts.size == Math.ceilDiv(header.totalBytes, PolicyFrame.PART_BYTES))
        for ((index, part) in parts.withIndex()) {
            if (part != null) require(Base64.getDecoder().decode(part).size == partSize(index))
        }
        if (sealed) requireNotNull(command())
    }

    fun matches(frame: PolicyFrame): Boolean =
        header.changeId == frame.changeId && header.changeSeq == frame.changeSeq && header.commandHash == frame.commandHash &&
            header.totalBytes == frame.totalBytes && header.previousHash == frame.previousHash

    private fun partSize(index: Int): Int = minOf(header.totalBytes - index * PolicyFrame.PART_BYTES, PolicyFrame.PART_BYTES)

    fun add(frame: PolicyFrame): Boolean {
        val index = frame.index
        if (index !in parts.indices || frame.payload.size != partSize(index)) return false
        val value = Base64.getEncoder().encodeToString(frame.payload)
        if (parts[index] != null) return parts[index] == value
        if (sealed) return false
        parts[index] = value
        return true
    }

    fun seal(): Boolean {
        if (command() == null) return false
        sealed = true
        return true
    }

    fun command(): TradingPolicyChange? {
        val out = ByteArrayOutputStream(header.totalBytes)
        for (part in parts) out.write(Base64.getDecoder().decode(part ?: return null))
        val body = out.toByteArray()
        if (PolicyCodec.hash(body) != header.commandHash) return null
        val change =
            try {
                PolicyCodec.decodeChange(body)
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: ArithmeticException) {
                return null
            }
        return change.takeIf {
            it.changeId == header.changeId && it.changeSeq == header.changeSeq && it.previousHash == header.previousHash
        }
    }

    fun snapshot() = header.copy(locked = locked, parts = java.util.Collections.unmodifiableList(ArrayList(parts)), sealed = sealed)

    companion object {
        fun begin(frame: PolicyFrame) =
            PolicyAssembly(
                PolicyPreparation(
                    frame.changeSeq,
                    frame.changeId,
                    frame.previousHash,
                    frame.commandHash,
                    frame.totalBytes,
                    List(Math.ceilDiv(frame.totalBytes, PolicyFrame.PART_BYTES)) { null },
                    false,
                ),
            )
    }
}
