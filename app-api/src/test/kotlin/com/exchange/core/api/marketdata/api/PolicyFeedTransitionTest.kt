package com.exchange.core.api.marketdata.api

import com.exchange.core.api.config.ArchiveMarketDataConfig
import com.exchange.core.api.config.MarketPublicationReadiness
import com.exchange.core.api.config.OrderQueryArchiveNodes
import com.exchange.core.api.marketdata.application.model.PublicMarketCatalogRead
import com.exchange.core.api.marketdata.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.marketdata.infrastructure.redis.RedisMarketDataCacheWorker
import com.exchange.core.api.trading.application.CandleQueryUseCaseImpl
import com.exchange.core.api.trading.application.OrderQueryUseCaseImpl
import com.exchange.core.api.trading.application.model.OrderQueryCode
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.infrastructure.aeron.PolicyExpansionFixture
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveRead
import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveSource
import com.exchange.core.api.trading.infrastructure.aeron.configuration.PolicyExpansion
import com.exchange.core.api.trading.infrastructure.aeron.feed.PublicOrderBookWorker
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.api.trading.infrastructure.codec.order.PolicySignature
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCodec
import com.exchange.core.api.trading.infrastructure.codec.order.SplitOrderDeliveryCommand
import com.exchange.core.api.trading.infrastructure.persistence.CandleProjectionWorker
import com.exchange.core.api.trading.infrastructure.persistence.PostgresCandleProjection
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore
import com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryStore
import com.exchange.core.support.OrderQueryTestDatabase
import com.exchange.core.trading.policy.PolicyFrame
import com.exchange.core.trading.policy.PolicyTransfer
import com.exchange.core.trading.policy.TradingPolicyRelease
import com.exchange.core.trading.request.topology.TradingServiceRole
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class PolicyFeedTransitionTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `서명한 확장 명령이 DB보다 앞서면 후속 구성을 기다리고 조회 재기동 뒤에도 준비된 시세만 게시한다`() {
        val fixture = PolicyExpansionFixture(directory)
        OrderQueryTestDatabase().use { database ->
            val dataSource = checkNotNull(database.jdbc().dataSource)
            Flyway
                .configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            Redis().use { redis ->
                redis.start()
                val url = "redis://${redis.host}:${redis.getMappedPort(6379)}"
                RedisMarketDataCache(
                    url,
                    fixture.original.fundsLineage,
                    JsonMapper.builder().addModule(KotlinModule.Builder().build()).build(),
                ).use { cache ->
                    awaitEmptyCatalog(cache)
                    val projection = Projection(fixture, database, cache)
                    projection.verify(restarting = false)
                    assertEquals(0, redis.execInContainer("redis-cli", "FLUSHDB").exitCode)
                    projection.verify(restarting = true)
                }
            }
        }
    }

    private fun awaitEmptyCatalog(cache: RedisMarketDataCache) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val unavailable = PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_UNAVAILABLE)
        var result = cache.catalog()
        while (result == unavailable && System.nanoTime() < deadline) {
            Thread.sleep(50)
            result = cache.catalog()
        }
        assertEquals(PublicMarketCatalogRead.Unavailable(OrderQueryCode.QUERY_NOT_READY), result)
    }

    private class Projection(
        private val fixture: PolicyExpansionFixture,
        database: OrderQueryTestDatabase,
        private val cache: RedisMarketDataCache,
    ) {
        private val boot = fixture.original
        private val registry = AtomicReference(boot)
        private val jdbc = NamedParameterJdbcTemplate(database.jdbc())
        private val manager = DataSourceTransactionManager(checkNotNull(database.jdbc().dataSource))
        private val nodes =
            OrderQueryArchiveNodes(
                listOf(fixture.node(TradingServiceRole.FUNDS)),
                listOf(fixture.node(TradingServiceRole.MATCHING)),
            )
        private val funds = Log(fixture)
        private val matching = Log(fixture)
        private val one = requireNotNull(fixture.first.release)
        private val two = requireNotNull(fixture.second.release)
        private var publishedHash: String? = null

        fun verify(restarting: Boolean) {
            val namespace = OrderQueryNamespace(boot.fundsLineage, setOf("BTC-USDT"))
            val store = PostgresOrderQueryStore(namespace, jdbc, manager)
            val projection = PostgresOrderQueryFeedStore(store, jdbc)
            val candles = PostgresCandleProjection(store, jdbc)
            if (!restarting) funds.append(PolicyTransfer.transfer(fixture.first))
            val worker =
                ArchiveOrderQueryFeedWorker(
                    projection,
                    namespace,
                    "transition",
                    boot,
                    funds.source,
                    mapOf(boot.matchingLineage to matching.source),
                    currentConfiguration = registry::get,
                )
            worker.use { feed ->
                val catalog = ArchiveMarketDataConfig().archiveMarketCatalogSource(nodes, feed, projection, MockEnvironment())
                val ready = MarketPublicationReadiness(feed, catalog, cache)
                val books = PublicOrderBookWorker(boot, { matching.source }, currentConfiguration = registry::get)
                books.use {
                    books.start()
                    val marketData =
                        RedisMarketDataCacheWorker(
                            namespace.markets,
                            cache,
                            OrderQueryUseCaseImpl(store, books::read),
                            CandleQueryUseCaseImpl(candles),
                            candles,
                            catalog,
                            publishStaticCatalog = false,
                        )
                    CandleProjectionWorker(namespace::markets, candles).use { charts ->
                        charts.start()
                        marketData.use {
                            marketData.start()

                            fun publish(release: TradingPolicyRelease) {
                                await(feed) {
                                    try {
                                        val hash = cache.publishPolicy(release, catalog, publishedHash)
                                        if (release === two) publishedHash = hash
                                        ready.ready(release)
                                    } catch (_: IllegalStateException) {
                                        false
                                    }
                                }
                            }
                            if (!restarting) {
                                publish(one)
                                val plan = fixture.second
                                matching.append(listOf(PolicyExpansion.install(boot, plan)))
                                val proofs = mapOf(boot.matchingLineage to matching.position)
                                funds.append(
                                    PolicyTransfer.transfer(plan).dropLast(1) + PolicyExpansion.lock(plan) +
                                        PolicyExpansion.commit(boot, plan, proofs),
                                )
                                await(feed) { feed.verifiedConfiguration == null }
                                assertFalse(ready.ready(two))
                                assertEquals("1", assertIs<PublicMarketCatalogRead.Ready>(cache.catalog()).catalog.configurationVersion)
                                registry.set(PolicyExpansion.next(boot, plan))
                            }
                            await(feed) { feed.verifiedConfigurationVersion == 2L }
                            assertFalse(ready.ready(two))
                            if (!restarting) {
                                val serving = assertIs<PublicMarketCatalogRead.Ready>(cache.catalog()).catalog
                                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                                await(feed) { System.nanoTime() > deadline && cache.hasVerifiedPublication(serving) }
                            }
                            publish(two)
                            assertFalse(ready.ready(one))
                            val markets = assertIs<PublicMarketCatalogRead.Ready>(cache.catalog()).catalog.markets
                            assertEquals(setOf("BTC-USDT", "SUI-USDT"), markets.map { it.marketId }.toSet())
                            assertEquals("PREPARING", markets.single { it.marketId == "SUI-USDT" }.rules?.status)
                            assertEquals(0L, cache.orderBook("SUI-USDT").asOfMatchingResultSequence)
                            assertEquals(0L, projection.progress().admissionThrough)
                        }
                    }
                }
            }
        }

        private fun await(
            feed: ArchiveOrderQueryFeedWorker,
            condition: () -> Boolean,
        ) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (!condition()) {
                check(!feed.configurationVerificationFailed && System.nanoTime() < deadline) {
                    "조회 구성 검증 실패: ${feed.verifiedConfigurationVersion}, ${cache.catalog()}"
                }
                Thread.sleep(50)
            }
        }
    }

    private class Log(
        private val fixture: PolicyExpansionFixture,
    ) {
        private val codec = SplitOrderDeliveryCodec(fixture.original.inputContractVersion)

        @Volatile private var frames = listOf(frame(1L, SplitOrderDeliveryCommand.InitializeRole(fixture.original.topologySha256)))
        val position: Long get() = frames.last().position
        val source =
            SplitArchiveSource { after, consume ->
                val current = frames
                current.filter { it.position > after }.forEach(consume)
                SplitArchiveRead(current.last().position, true)
            }

        fun append(policy: List<PolicyFrame>) {
            val offset = frames.size + 1L
            frames = frames +
                policy.mapIndexed { index, item ->
                    frame(offset + index, SplitOrderDeliveryCommand.ApplyPolicy(item, PolicySignature.sign(item, fixture.privateKey)))
                }
        }

        private fun frame(
            sequence: Long,
            command: SplitOrderDeliveryCommand,
        ) = RecordedApplicationFrame(codec.encode(sequence, command), sequence * 64, 0, 1, 1_793_664_000_000L + sequence)
    }

    private class Redis : GenericContainer<Redis>("redis:7.4-alpine") {
        init {
            withExposedPorts(6379)
        }
    }
}
