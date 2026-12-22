package com.exchange.core.api.trading.infrastructure.recovery.backup

import com.exchange.core.api.trading.infrastructure.aeron.archive.SplitArchiveProjection
import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration
import com.exchange.core.api.trading.infrastructure.aeron.recording.RecordedApplicationFrame
import com.exchange.core.common.MarketId
import com.exchange.core.trading.request.topology.TradingServiceRole

/** 단일 마켓 외부 증명은 동일한 실행 구성에서 재생한 원본에만 적용한다. */
internal class SingleMarketRecoveryReplay(
    role: TradingServiceRole,
    configuration: SplitTradingConfiguration,
) {
    private val originalVersion = configuration.topology.fundsManifest.configurationVersion

    init {
        require(configuration.topology.fundsManifest.markets.size == 1 && configuration.previousConfiguration == null) {
            "외부 보호 위치는 단일 마켓과 단일 구성에서만 발행합니다"
        }
    }

    private val projection = SplitArchiveProjection(role, configuration, captureRecoveryFacts = role == TradingServiceRole.FUNDS)

    val isReady: Boolean get() = projection.isReady

    fun retiredThrough(marketId: MarketId): Long = projection.retiredThrough(marketId)

    fun apply(frame: RecordedApplicationFrame) =
        projection.apply(frame).also {
            val applied = projection.activeConfigurationVersion
            check(!projection.hasLockedExpansion && (applied == null || applied == originalVersion)) {
                "마켓 확장 이후의 외부 복구는 담당별 전달·정산 증명이 필요합니다"
            }
        }
}
