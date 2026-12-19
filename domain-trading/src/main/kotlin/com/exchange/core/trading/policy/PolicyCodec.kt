package com.exchange.core.trading.policy

import com.exchange.core.market.OrderRules
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import com.exchange.core.trading.request.tradingTextBytes
import java.io.IOException
import java.nio.BufferUnderflowException
import java.security.MessageDigest
import java.util.HexFormat

object PolicyCodec {
    const val MAX_CHANGE_BYTES = 256 * 1_024
    const val MAX_CONTEXT_BYTES = 2_048
    const val MAX_STAMP_BYTES = 384
    const val MAX_SNAPSHOT_BYTES = 2 * 1_024 * 1_024
    const val MAX_FRAME_BYTES = PolicyFrame.PART_BYTES + 1_024
    internal const val MAX_TEXT_BYTES = 256
    private const val INITIAL_RULE_HEADER_BYTES = 4 * Int.SIZE_BYTES + 2 * Long.SIZE_BYTES
    private const val BAND_BYTES = 2 * Long.SIZE_BYTES
    const val MAX_INITIAL_RULE_BYTES = INITIAL_RULE_HEADER_BYTES + MAX_TEXT_BYTES + OrderRules.MAX_BANDS * BAND_BYTES
    private const val INITIAL_RULES = 0x52554c01
    private const val RELEASE = 0x52454c01
    private const val COMMAND = 0x434d4401
    private const val CONTEXT = 0x43545801
    private const val STAMP = 0x53545001
    private const val SNAPSHOT = 0x534e5001
    private const val FRAME = 0x46524d01
    private const val REPLY = 0x52504c01

    fun hash(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun encodeInitialRules(rules: OrderRules): ByteArray = encode(INITIAL_RULES, initialRuleSize(rules)) { initialRules(rules) }

    fun decodeInitialRules(bytes: ByteArray): OrderRules =
        decode(bytes, INITIAL_RULES, MAX_INITIAL_RULE_BYTES, ::encodeInitialRules, PolicyReader::initialRules)

    internal fun initialRuleSize(rules: OrderRules): Int {
        val unit = requireNotNull(rules.initial)
        require(rules.isConfigured)
        val assetBytes = tradingTextBytes(unit.assetId.value)
        require(assetBytes <= MAX_TEXT_BYTES) { "quote asset exceeds policy text limit" }
        return INITIAL_RULE_HEADER_BYTES + assetBytes + rules.bands.size * BAND_BYTES
    }

    fun encodeRelease(release: TradingPolicyRelease) = encode(RELEASE, MAX_CHANGE_BYTES) { release(release) }

    fun decodeRelease(bytes: ByteArray) = decode(bytes, RELEASE, MAX_CHANGE_BYTES, ::encodeRelease, PolicyReader::release)

    fun encodeChange(change: TradingPolicyChange) = encode(COMMAND, MAX_CHANGE_BYTES) { change(change) }

    fun decodeChange(bytes: ByteArray) = decode(bytes, COMMAND, MAX_CHANGE_BYTES, ::encodeChange, PolicyReader::change)

    fun encodeContext(context: TradingMarketContext): ByteArray =
        PolicyContextBody.forOrder(context).encode(CONTEXT, requireNotNull(context.stamp).termsHash)

    /** 전달 용량 계산 중에는 같은 주문의 정책을 반복해서 직렬화하지 않는다. */
    internal fun contextSize(context: TradingMarketContext): Int {
        fun text(value: String) = Int.SIZE_BYTES + tradingTextBytes(value)

        fun optionalLong(value: Long?) = 1 + if (value == null) 0 else Long.SIZE_BYTES

        val market = context.market
        val rules = market.rules
        val fees = context.feePolicySnapshot
        val stamp = requireNotNull(context.stamp)
        val identity = 3 * Int.SIZE_BYTES + text(market.marketId.value) + text(market.baseAssetId.value) + text(market.quoteAssetId.value)
        val units = 3 * Long.SIZE_BYTES + 1 + if (market.marketOrderProtectionBps == null) 0 else Int.SIZE_BYTES
        val bands = Int.SIZE_BYTES + rules.bands.size * 2 * Long.SIZE_BYTES
        val limits = optionalLong(rules.minimumAmount) + optionalLong(rules.maximumAmount)
        val rate = text(fees.productType.name) + text(fees.feeTier.name) + 3 * Long.SIZE_BYTES
        val origin = 4 * Long.SIZE_BYTES + text(stamp.tierId) + 1 + text(stamp.scheduleId) + 3 * 32
        return (identity + units + bands + limits + rate + origin).also { require(it <= MAX_CONTEXT_BYTES) }
    }

    fun decodeContext(bytes: ByteArray) = decode(bytes, CONTEXT, MAX_CONTEXT_BYTES, ::encodeContext, PolicyReader::context)

    fun encodeStamp(stamp: PolicyStamp) = encode(STAMP, MAX_STAMP_BYTES) { stamp(stamp) }

    fun decodeStamp(bytes: ByteArray) = decode(bytes, STAMP, MAX_STAMP_BYTES, ::encodeStamp, PolicyReader::stamp)

    fun encodeSnapshot(snapshot: PolicySnapshot): ByteArray {
        val body = encode(SNAPSHOT, MAX_SNAPSHOT_BYTES - 32) { snapshot(snapshot) }
        return body + MessageDigest.getInstance("SHA-256").digest(body)
    }

    fun decodeSnapshot(bytes: ByteArray): PolicySnapshot {
        require(bytes.size in 36..MAX_SNAPSHOT_BYTES)
        val body = bytes.copyOf(bytes.size - 32)
        val parsed = read(body, SNAPSHOT, PolicyReader::snapshot)
        require(encodeSnapshot(parsed).contentEquals(bytes)) { "policy snapshot digest differs" }
        return parsed
    }

    fun encodeFrame(frame: PolicyFrame) = encode(FRAME, MAX_FRAME_BYTES) { frame(frame) }

    fun decodeFrame(bytes: ByteArray) = decode(bytes, FRAME, MAX_FRAME_BYTES, ::encodeFrame, PolicyReader::frame)

    fun encodeReply(reply: PolicyReply) = encode(REPLY, MAX_FRAME_BYTES) { reply(reply) }

    fun decodeReply(bytes: ByteArray) = decode(bytes, REPLY, MAX_FRAME_BYTES, ::encodeReply, PolicyReader::reply)

    private fun encode(
        kind: Int,
        max: Int,
        write: PolicyWriter.() -> Unit,
    ): ByteArray =
        PolicyWriter().run {
            int(kind)
            write()
            bytes().also { require(it.size <= max) { "policy exceeds byte budget" } }
        }

    private fun <T> decode(
        bytes: ByteArray,
        kind: Int,
        max: Int,
        canonical: (T) -> ByteArray,
        parse: PolicyReader.() -> T,
    ): T {
        require(bytes.size in 4..max)
        val value = read(bytes, kind, parse)
        require(canonical(value).contentEquals(bytes)) { "non-canonical policy encoding" }
        return value
    }

    private fun <T> read(
        bytes: ByteArray,
        kind: Int,
        parse: PolicyReader.() -> T,
    ): T =
        try {
            PolicyReader(bytes).run {
                require(int() == kind) { "unknown policy format" }
                parse().also { end() }
            }
        } catch (truncated: BufferUnderflowException) {
            throw IllegalArgumentException("truncated policy", truncated)
        } catch (invalid: IOException) {
            throw IllegalArgumentException("malformed policy", invalid)
        }
}
