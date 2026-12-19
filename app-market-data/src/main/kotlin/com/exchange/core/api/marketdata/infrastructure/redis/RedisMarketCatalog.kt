package com.exchange.core.api.marketdata.infrastructure.redis

import com.exchange.core.api.marketdata.application.model.PublicMarketAccess
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalog
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.marketdata.candle.CandleInterval
import io.lettuce.core.RedisException
import io.lettuce.core.ScriptOutputType
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.type.LogicalType
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

internal class RedisMarketCatalog(
    private val connection: RedisMarketConnection,
    private val keys: MarketDataKeys,
    private val json: JsonMapper,
    private val legacyMarkets: Set<String>?,
) {
    private val legacyProbeKeys = legacyMarkets.orEmpty().flatMap { listOf(keys.key(it, "book", null), keys.key(it, "ticker", null)) }

    private val catalogReader =
        json
            .rebuild()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
            ).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual) { config ->
                listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)
                    .forEach { config.setCoercion(it, CoercionAction.Fail) }
            }.build()
            .readerFor(RedisCatalogDocument::class.java)

    @Volatile
    private var catalogObserved = false

    @Volatile
    private var legacyObserved = false

    fun catalog(): PublicMarketCatalogRead =
        MarketDataRead.read({ PublicMarketCatalogRead.Unavailable(it) }) {
            val encoded = connection.commands().get(keys.catalogKey)
            if (encoded == null) {
                PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_NOT_READY)
            } else {
                PublicMarketCatalogRead.Ready(observeAndDecodeCatalog(encoded))
            }
        }

    fun marketAccess(market: String): PublicMarketAccess =
        MarketDataRead.read({ PublicMarketAccess.CATALOG_UNAVAILABLE }) { readPublication(market, channel = null).access }

    private fun publicationKeys(catalog: PublicMarketCatalog): Array<String> {
        val version = catalog.configurationVersion
        return buildList {
            add(keys.catalogKey)
            add(keys.progress(version))
            for (market in catalog.markets) {
                add(keys.key(market.marketId, "book", version))
                add(keys.key(market.marketId, "ticker", version))
                for (interval in CandleInterval.entries) add(keys.key(market.marketId, keys.candlesChannel(interval), version))
            }
        }.toTypedArray()
    }

    fun hasVerifiedPublication(catalog: PublicMarketCatalog): Boolean =
        MarketDataRead.read({ false }) {
            val verified: Long =
                connection.commands().eval(
                    MarketDataScripts.VERIFY_CATALOG,
                    ScriptOutputType.INTEGER,
                    publicationKeys(catalog),
                    json.writeValueAsString(RedisCatalogDocument.from(catalog)),
                )
            verified == 1L
        }

    /** Redis 응답을 놓쳐도 명령 유효 기간이 끝날 때까지 원본 잠금을 유지한다. */
    fun publishCatalog(catalog: PublicMarketCatalog): Boolean {
        val version = catalog.configurationVersion
        val commands = connection.commands()
        val current = MarketDataRead.read({ null }) { commands.get(keys.catalogKey) }
        val damaged =
            current?.takeIf { encoded ->
                MarketDataRead.read({ true }) {
                    observeAndDecodeCatalog(encoded)
                    false
                }
            }
        val (seconds, micros) = commands.time()
        val redisDeadline = seconds.toLong() * 1_000 + micros.toLong() / 1_000 + PUBLICATION_VALID_MS
        val lockDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PUBLICATION_VALID_MS)
        try {
            val published: Long =
                commands.eval(
                    MarketDataScripts.PUBLISH_CATALOG,
                    ScriptOutputType.INTEGER,
                    publicationKeys(catalog),
                    version,
                    json.writeValueAsString(RedisCatalogDocument.from(catalog)),
                    redisDeadline.toString(),
                    damaged.orEmpty(),
                    catalog.policyVersion ?: "0",
                    catalog.publicHash.orEmpty(),
                )
            return published == 1L
        } catch (error: RedisException) {
            waitForPublicationExpiry(lockDeadline)
            throw error
        }
    }

    private fun waitForPublicationExpiry(deadlineNanos: Long) {
        var interrupted = Thread.interrupted()
        var remaining = deadlineNanos - System.nanoTime()
        while (remaining > 0) {
            LockSupport.parkNanos(remaining)
            interrupted = Thread.interrupted() || interrupted
            remaining = deadlineNanos - System.nanoTime()
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    fun readPublication(
        market: String,
        channel: String?,
    ): MarketPublication {
        val legacyAllowed = legacyMarkets != null && !catalogObserved
        val confirmedLegacy = legacyAllowed && legacyObserved
        val probes = if (legacyAllowed && !confirmedLegacy) legacyProbeKeys else emptyList()
        val legacyFrame = if (channel == null) keys.catalogKey else keys.key(market, channel, null)
        val values: List<String?> =
            connection.commands().eval(
                MarketDataScripts.READ_MARKET,
                ScriptOutputType.MULTI,
                (listOf(keys.catalogKey, legacyFrame) + probes).toTypedArray(),
                "${keys.prefix}:generation:",
                if (channel == null) "" else ":$market:$channel",
                if (confirmedLegacy) "1" else "0",
            )
        val catalog = values[0]
        if (catalog != null) {
            val access = if (observeAndDecodeCatalog(catalog).contains(market)) PublicMarketAccess.ACTIVE else PublicMarketAccess.UNKNOWN
            return MarketPublication(access, values[1])
        }
        if (values[2] == "1" && !catalogObserved) {
            legacyObserved = true
            val access = if (market in legacyMarkets.orEmpty()) PublicMarketAccess.ACTIVE else PublicMarketAccess.UNKNOWN
            return MarketPublication(access, values[1])
        }
        return MarketPublication(PublicMarketAccess.CATALOG_UNAVAILABLE, encoded = null)
    }

    /** 새 목록을 한 번 받았다면 파싱이 실패해도 이전 마켓 목록으로 돌아가지 않는다. */
    private fun observeAndDecodeCatalog(encoded: String): PublicMarketCatalog {
        catalogObserved = true
        return catalogReader.readValue<RedisCatalogDocument?>(encoded)?.catalog()
            ?: throw InvalidMarketCatalogException()
    }

    private companion object {
        private const val PUBLICATION_VALID_MS = 200L
    }
}
