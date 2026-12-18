package com.exchange.core.api.trading.infrastructure.aeron.bootstrap

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.recording.SPLIT_ARCHIVE_APPLIED_TYPE_ID
import com.exchange.core.api.trading.infrastructure.aeron.recording.splitArchiveAppliedLabel
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitTradingNodeSettings
import io.aeron.Aeron
import io.aeron.Counter

/** 검증된 구성 이력의 각 조회 독자가 같은 서비스 적용 위치를 끊김 없이 관측한다. */
internal class SplitArchiveProgress(
    private val client: Aeron,
    private val settings: SplitTradingNodeSettings,
) : AutoCloseable {
    private val counters = linkedMapOf<String, Counter>()
    private var active: SplitTradingConfiguration? = null
    private var registered = emptyArray<Counter>()

    init {
        register(settings.configuration.resultTopologySha256)
        registered = counters.values.toTypedArray()
    }

    private fun register(fingerprint: String) {
        counters.getOrPut(fingerprint) {
            client.addCounter(
                SPLIT_ARCHIVE_APPLIED_TYPE_ID,
                splitArchiveAppliedLabel(settings.clusterId, settings.transport.memberId, fingerprint),
            )
        }
    }

    fun publish(
        configuration: SplitTradingConfiguration,
        position: Long,
    ) {
        if (active !== configuration && configuration.policyPublicKey != null) {
            for (version in generateSequence(configuration) { it.previousConfiguration }) {
                register(version.resultTopologySha256)
            }
            registered = counters.values.toTypedArray()
            active = configuration
        }
        for (counter in registered) counter.setRelease(position)
    }

    override fun close() {
        counters.values.forEach(Counter::close)
    }
}
