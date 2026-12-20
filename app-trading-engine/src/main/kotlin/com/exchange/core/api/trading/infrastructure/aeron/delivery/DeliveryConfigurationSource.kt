package com.exchange.core.api.trading.infrastructure.aeron.delivery

import com.exchange.core.api.trading.infrastructure.aeron.configuration.SplitTradingConfiguration

/** 세대가 바뀔 때 활성 배치를 읽는다. 고정 배치 전용 source는 기동 설정만 사용한다. */
interface DeliveryConfigurationSource {
    val runtimeConfiguration: SplitTradingConfiguration? get() = null
}

/** 지문에는 담당 전체와 전송 한도가 포함된다. 전환할 때마다 append-only 생성 검사를 통과한 체인만 따른다. */
internal fun DeliveryConfigurationSource.successorOf(bound: SplitTradingConfiguration): SplitTradingConfiguration? {
    val active = runtimeConfiguration ?: return null
    if (active.resultTopologySha256 == bound.resultTopologySha256) return null
    require(active.archiveQueryEnabled && bound.archiveQueryEnabled)
    require(
        generateSequence(active.previousConfiguration) { it.previousConfiguration }
            .any { it.resultTopologySha256 == bound.resultTopologySha256 },
    ) { "전달 작업에 이전 실행 배치와 이어지지 않은 구성을 사용할 수 없습니다" }
    return active
}
