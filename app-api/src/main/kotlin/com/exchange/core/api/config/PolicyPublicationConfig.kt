package com.exchange.core.api.config

import com.exchange.core.api.market.infrastructure.persistence.PostgresPolicyStore
import com.exchange.core.api.marketdata.application.port.PublicMarketCatalogSource
import com.exchange.core.api.marketdata.infrastructure.redis.RedisMarketDataCache
import com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker
import com.exchange.core.trading.policy.PolicyTopology
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

@Configuration(proxyBeanMethods = false)
@TradingWasOnly
@ConditionalOnProperty(name = ["exchange.market-data.redis-publisher"], havingValue = "true")
@ConditionalOnExpression("\${exchange.policy-admin.enabled:false} or \${exchange.policy-publication.enabled:false}")
internal class PolicyPublicationConfig {
    @Bean
    internal fun marketPublicationReadiness(
        feed: ArchiveOrderQueryFeedWorker,
        source: PublicMarketCatalogSource,
        cache: RedisMarketDataCache,
    ) = MarketPublicationReadiness(feed, source, cache)

    @Bean(destroyMethod = "close")
    internal fun policyPublicationScheduler(
        store: PostgresPolicyStore,
        cache: RedisMarketDataCache,
        source: PublicMarketCatalogSource,
        feed: ArchiveOrderQueryFeedWorker,
    ): ScheduledExecutorService {
        val logger = LoggerFactory.getLogger(javaClass)
        val executor = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("market-policy-publication").factory())
        var unavailable = false
        executor.scheduleWithFixedDelay({
            try {
                val verified = feed.verifiedConfiguration ?: return@scheduleWithFixedDelay
                val topology = verified.topology
                val manifest = topology.fundsManifest
                val lineage = PolicyTopology.lineage(manifest.lineage)
                val hash = PolicyTopology.configurationHash(manifest, topology.assignments)
                store.publishCurrentOrSeed { applied, previousHash ->
                    check(feed.verifiedConfiguration === verified)
                    val release = applied.release
                    check(applied.lineage == lineage && release.configurationVersion == manifest.configurationVersion)
                    check(release.configurationHash == hash)
                    cache.publishPolicy(release, source, previousHash)
                }
                unavailable = false
            } catch (failure: RuntimeException) {
                if (!unavailable && !executor.isShutdown) logger.warn("거래 정책의 공개 목록을 갱신하지 못했습니다", failure)
                unavailable = true
            }
        }, 0, 1, TimeUnit.SECONDS)
        return executor
    }
}
