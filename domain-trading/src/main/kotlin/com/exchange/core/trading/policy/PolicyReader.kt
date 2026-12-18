package com.exchange.core.trading.policy

import com.exchange.core.common.AssetId
import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.fee.FeeProductType
import com.exchange.core.fee.FeeRate
import com.exchange.core.fee.FeeTier
import com.exchange.core.fee.MakerTakerFeeRates
import com.exchange.core.fee.TradingFeePolicySnapshot
import com.exchange.core.market.MarketDefinition
import com.exchange.core.market.OrderRules
import com.exchange.core.market.PriceTickBand
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import com.exchange.core.trading.request.topology.PolicyStamp
import com.exchange.core.trading.request.topology.TradingMarketContext
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.util.HexFormat

internal class PolicyReader(
    bytes: ByteArray,
) {
    private val data = DataInputStream(ByteArrayInputStream(bytes))

    fun end() = require(data.available() == 0) { "trailing policy bytes" }

    fun int(): Int = data.readInt()

    private fun long(): Long = data.readLong()

    private fun bool(): Boolean = data.readUnsignedByte().also { require(it <= 1) } == 1

    private fun text(max: Int = 256): String = block(max).decodeToString(throwOnInvalidSequence = true)

    private fun digest(): String = HexFormat.of().formatHex(ByteArray(32).also(data::readFully))

    private fun block(max: Int): ByteArray {
        val size = int()
        require(size in 0..minOf(max, data.available()))
        return ByteArray(size).also(data::readFully)
    }

    private fun <T> optional(read: () -> T): T? = if (bool()) read() else null

    private fun <T> collection(
        max: Int,
        read: () -> T,
    ): List<T> {
        val count = int()
        require(count in 0..minOf(max, data.available()))
        return java.util.Collections.unmodifiableList(List(count) { read() })
    }

    fun change() =
        TradingPolicyChange(
            text(),
            long(),
            text(),
            text(64),
            long(),
            long(),
            optional(::release),
            collection(1_024) { PolicyMemberChange(UserId(text()), long(), optional { text(64) }) },
            collection(128) { PolicyAssignment(MarketId(text()), int(), text(), long()) },
        )

    fun release() =
        TradingPolicyRelease(
            long(),
            long(),
            long(),
            digest(),
            text(64),
            collection(512) { PolicyAsset(AssetId(text()), int(), text(), bool()) },
            collection(128) { PolicyTier(text(64), text(), bool()) },
            collection(128, ::market),
        )

    private fun market() =
        PolicyMarket(
            MarketId(text()),
            AssetId(text()),
            AssetId(text()),
            long(),
            long(),
            optional(::int),
            PolicyMarketStatus.valueOf(text()),
            long(),
            collection(32, ::band),
            collection(4) {
                PolicyLimit(
                    OrderType.valueOf(text()),
                    Side.valueOf(text()),
                    optional(::long),
                    optional(::long),
                    java.util.Set.copyOf(collection(4) { TimeInForce.valueOf(text()) }),
                )
            },
            text(64),
            long(),
            java.util.Map.copyOf(collection(128) { text(64) to rates() }.toMap()),
        )

    private fun band() = PriceTickBand(long(), long())

    private fun rates() = MakerTakerFeeRates(FeeRate(long()), FeeRate(long()))

    fun stamp() = PolicyStamp(long(), long(), long(), long(), text(64), bool(), text(64), digest(), digest(), digest())

    fun context(): TradingMarketContext {
        val ordinal = int()
        val id = MarketId(text())
        val base = AssetId(text())
        val quote = AssetId(text())
        val scale = int()
        val tick = long()
        val step = long()
        val entry = long()
        val protection = optional(::int)
        val rules = OrderRules(collection(32, ::band), optional(::long), optional(::long))
        val market = MarketDefinition(id, base, quote, scale, tick, step, protection, entryStep = entry, rules = rules)
        val fees = TradingFeePolicySnapshot(FeeProductType.valueOf(text()), FeeTier.of(text(64)), long(), rates())
        return TradingMarketContext(market, fees, ordinal, stamp()).also {
            require(ordinal >= 0 && it.stamp?.tierId == fees.feeTier.name)
        }
    }

    fun decision() = PolicyDecision(long(), text(), digest(), PolicyOutcome.valueOf(text()), long(), long(), long(), optional { text() })

    fun snapshot() =
        PolicySnapshot(
            optional(::release),
            collection(4_096) { PolicyMember(UserId(text()), long(), optional { text(64) }) },
            optional(::decision),
            optional {
                PolicyPreparation(
                    long(),
                    text(),
                    text(64),
                    digest(),
                    int(),
                    collection(32) { optional { text(12 * 1_024) } },
                    bool(),
                    bool(),
                )
            },
            long(),
            long(),
        )

    fun frame() =
        PolicyFrame(
            PolicyAction.valueOf(text()),
            text(),
            long(),
            text(),
            text(64),
            digest(),
            int(),
            int(),
            block(PolicyFrame.PART_BYTES),
        )

    fun reply() = PolicyReply(text(), optional(::decision))
}
