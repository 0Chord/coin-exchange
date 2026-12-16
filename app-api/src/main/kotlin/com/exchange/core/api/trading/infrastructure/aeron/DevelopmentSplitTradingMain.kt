package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentSplitTradingNode
import com.exchange.core.api.trading.infrastructure.aeron.cli.FundingEventLog
import com.exchange.core.api.trading.infrastructure.aeron.settings.SplitClusterSettings

/** 명시한 개발 모드의 실제 실행 진입점이다. 일반 HTTP와 인증·인가는 변경하지 않는다. */
fun main() {
    val settings = SplitClusterSettings().node()
    DevelopmentSplitTradingNode.start(settings).use { node ->
        Runtime.getRuntime().addShutdownHook(Thread(node::close, "split-trading-shutdown"))
        FundingEventLog.write(
            mapOf(
                "kind" to "SPLIT_RUNTIME_READY",
                "role" to settings.role.name,
                "mode" to settings.mode,
                "memberId" to settings.transport.memberId,
                "pid" to ProcessHandle.current().pid(),
                "clusterId" to settings.clusterId,
                "storageLevels" to node.storageLevels,
                "topologySha256" to settings.configuration.topologySha256,
                "resultTopologySha256" to if (settings.resultDeliveryEnabled) settings.configuration.resultTopologySha256 else null,
                "tradingReady" to node.tradingReady,
            ),
        )
        while (!node.isClosed && node.error == null) Thread.sleep(100)
        node.error?.let { throw IllegalStateException("분리 개발 실행 실패", it) }
    }
}
