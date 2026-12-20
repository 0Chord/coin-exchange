package com.exchange.core.api.trading.infrastructure.aeron.market

import com.exchange.core.api.market.infrastructure.persistence.PostgresPolicyStore
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.trading.policy.PolicyTopology
import com.exchange.core.trading.policy.TradingPolicyChange
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class AppliedTradingConfigurations(
    private val boot: SplitTradingConfiguration,
    private val store: PostgresPolicyStore,
    val expand: (SplitTradingConfiguration, TradingPolicyChange) -> SplitTradingConfiguration,
) : AutoCloseable {
    private val scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("applied-policy-topology").factory())
    private val logger = LoggerFactory.getLogger(javaClass)

    private var verified = false

    @Volatile private var latest = boot

    fun start() {
        refresh()
        var unavailable = false
        scheduler.scheduleWithFixedDelay({
            try {
                refresh()
                unavailable = false
            } catch (failure: Exception) {
                if (!unavailable && !scheduler.isShutdown) {
                    logger.warn("마지막 검증된 거래 구성을 유지합니다 ({})", failure.javaClass.simpleName)
                }
                unavailable = true
            }
        }, 500, 500, TimeUnit.MILLISECONDS)
    }

    fun current(): SplitTradingConfiguration = latest

    @Synchronized
    fun refresh(): SplitTradingConfiguration {
        val version = store.appliedConfigurationVersion()
        val known = latest.topology.fundsManifest.configurationVersion
        check(version >= known)
        if (version == known && verified) return latest
        if (version == known && version == boot.topology.fundsManifest.configurationVersion) {
            val release = store.active()
            val hash = PolicyTopology.configurationHash(boot.topology.fundsManifest, boot.topology.assignments)
            if (release.configurationVersion == known) {
                check(release.configurationHash == hash)
                verified = true
                return latest
            }
        }
        val target = store.appliedChanges().fold(boot, expand)
        check(target.topology.fundsManifest.configurationVersion >= version)
        verified = true
        latest = target
        return target
    }

    override fun close() {
        scheduler.close()
    }
}
