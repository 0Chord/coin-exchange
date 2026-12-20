@file:JvmName("DevelopmentFundingNodeKt")

package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.trading.infrastructure.aeron.bootstrap.DevelopmentFundingNode
import com.exchange.core.api.trading.infrastructure.aeron.cli.FundingEventLog
import com.exchange.core.api.trading.infrastructure.aeron.cli.FundingNodeFields
import com.exchange.core.api.trading.infrastructure.aeron.cli.TradingValueFields
import com.exchange.core.api.trading.infrastructure.aeron.service.FundingObservation
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.developmentClusterSettings
import com.exchange.core.trading.request.topology.TradingServiceRole
import java.nio.file.Path

/** 기본 HTTP 실행과 독립된 개발 진입점. 자금은 클라이언트의 명시 요청으로만 준비한다. */
fun main(args: Array<String>) {
    val environment = System.getenv()
    val serviceRole = TradingServiceRole.parse(environment["TRADING_SERVICE_ROLE"])
    serviceRole.requireRuntimeEnabled()
    val structured = args.contentEquals(arrayOf("--cluster-env"))
    require(structured || args.size in 1..2) { "사용법: 절대경로의새실행루트 [기준포트=19700] 또는 --cluster-env" }
    val config =
        if (structured) {
            developmentClusterSettings(environment)
        } else {
            DevelopmentFundingSettings(
                Path.of(args[0]),
                args.getOrNull(1)?.toInt() ?: 19700,
                markets = MarketSettingsLoader.load(environment),
                driverRoot = environment["FUNDING_DRIVER_ROOT"]?.let(Path::of),
                serviceRole = serviceRole,
            )
        }
    try {
        DevelopmentFundingNode.start(config).use { node ->
            val shutdown =
                Thread({
                    node.close()
                    if (structured) {
                        FundingEventLog.write(
                            mapOf(
                                "kind" to "STOPPED",
                                "runId" to config.runId,
                                "memberId" to config.memberId,
                                "closed" to node.isClosed,
                                "failure" to node.error?.toString(),
                            ),
                        )
                    }
                }, "development-funding-shutdown")
            Runtime.getRuntime().addShutdownHook(shutdown)
            try {
                if (structured) {
                    FundingEventLog.write(FundingNodeFields.ready(config, node))
                } else {
                    println(
                        "READY root=${config.runRoot} members=${config.members} driver=${config.driverDirectory} " +
                            "sync=${node.storageLevels} markets=${TradingValueFields.markets(config.markets)} " +
                            "marketConfigVersion=${config.markets.configurationVersion} marketConfigSha256=${config.markets.contentSha256}",
                    )
                }
                var last: FundingObservation? = null
                while (!node.awaitClosed(100)) {
                    val observed = node.observation
                    if (observed != null && observed !== last) {
                        val captured = node.captureObservation()
                        if (captured != null) {
                            if (structured) {
                                FundingEventLog.write(
                                    FundingNodeFields.applied(config, captured),
                                )
                            } else {
                                println("OBSERVATION $captured")
                            }
                        }
                        last = observed
                    }
                }
                node.error?.let { throw IllegalStateException("개발 노드가 오류로 중단됐습니다", it) }
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown)
                } catch (_: IllegalStateException) {
                }
            }
        }
    } catch (error: Throwable) {
        if (structured) {
            FundingEventLog.write(
                mapOf(
                    "kind" to "ERROR",
                    "runId" to config.runId,
                    "memberId" to config.memberId,
                    "failure" to error.toString(),
                ),
            )
        }
        throw error
    }
}
