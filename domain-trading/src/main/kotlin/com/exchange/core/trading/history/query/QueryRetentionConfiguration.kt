package com.exchange.core.trading.history.query

import com.exchange.core.common.MarketId
import com.exchange.core.trading.request.tradingTextBytes
import java.util.Collections

/** 고정 소비자와 한도를 복제 구성에 결속한다. null 구성은 기존 실행 계약을 유지한다. */
class QueryRetentionConfiguration(
    val consumerId: String,
    marketLimits: Map<MarketId, QueryRetentionLimits>,
    val maxEntries: Int = 4_096,
    val maxBytes: Long = 4L * 1_024 * 1_024,
    val capabilityVersion: Int = 1,
) {
    val marketLimits: Map<MarketId, QueryRetentionLimits> = Collections.unmodifiableMap(LinkedHashMap(marketLimits))

    init {
        require(consumerId.isNotBlank() && consumerId.none(Character::isISOControl) && tradingTextBytes(consumerId) <= 256) {
            "invalid query consumer identity"
        }
        require(this.marketLimits.isNotEmpty() && maxEntries > 0 && maxBytes > 0)
        require(capabilityVersion in 1..2) { "unsupported query retention capability" }
    }

    override fun equals(other: Any?): Boolean =
        other is QueryRetentionConfiguration && consumerId == other.consumerId && marketLimits == other.marketLimits &&
            maxEntries == other.maxEntries && maxBytes == other.maxBytes && capabilityVersion == other.capabilityVersion

    override fun hashCode(): Int = listOf(consumerId, marketLimits, maxEntries, maxBytes, capabilityVersion).hashCode()

    internal fun settlementRetention(): QueryRetentionConfiguration? {
        if (capabilityVersion < 2) return null
        // 마켓마다 다른 매칭 클러스터에서 보존 한도를 동시에 모두 사용할 수 있다.
        var entries = 0
        var bytes = 0L
        val effectiveLimits =
            marketLimits.mapValues { (_, limits) ->
                val effective = QueryRetentionLimits(minOf(maxEntries, limits.maxEntries), minOf(maxBytes, limits.maxBytes))
                entries = Math.addExact(entries, effective.maxEntries)
                bytes = Math.addExact(bytes, effective.maxBytes)
                effective
            }
        return QueryRetentionConfiguration(consumerId, effectiveLimits, entries, bytes, capabilityVersion)
    }
}
