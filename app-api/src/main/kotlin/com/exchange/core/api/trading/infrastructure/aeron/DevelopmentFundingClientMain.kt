@file:JvmName("DevelopmentFundingClientKt")

package com.exchange.core.api.trading.infrastructure.aeron

import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.trading.infrastructure.aeron.cli.DevelopmentFundingClient
import com.exchange.core.api.trading.infrastructure.aeron.cli.FundingEventLog
import com.exchange.core.api.trading.infrastructure.aeron.cli.FundingRequestOutcome
import com.exchange.core.api.trading.infrastructure.aeron.cli.FundingResultFields
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.developmentClusterSettings
import com.exchange.core.api.trading.infrastructure.codec.admission.DevelopmentBalanceCommandPayload
import com.exchange.core.common.Amount
import com.exchange.core.common.AssetId
import com.exchange.core.common.UserId
import com.exchange.core.ledger.opening.OpeningBalance
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import io.aeron.exceptions.AeronException
import org.agrona.concurrent.SleepingMillisIdleStrategy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** 금액은 Amount의 최소 단위로 입력한다. 이 실행은 지급 완료와 현재 잔고를 혼동하지 않는다. */
fun main(args: Array<String>) {
    val structured = args.firstOrNull() == "--cluster-env"
    require((structured && args.size == 7) || (!structured && args.size == 8)) {
        "사용법: 노드루트 기준포트 준비ID 사용자 자산 금액최소단위 원장ID 업무Instant 또는 --cluster-env 준비ID 사용자 자산 금액최소단위 원장ID 업무Instant"
    }
    val environment = System.getenv()
    val config =
        if (structured) {
            developmentClusterSettings(environment)
        } else {
            DevelopmentFundingSettings(Path.of(args[0]), args[1].toInt(), markets = MarketSettingsLoader.load(environment))
        }
    val values = if (structured) args.drop(1) else args.drop(2)
    val command =
        DevelopmentBalanceCommandPayload(
            OpeningBalance(values[0], UserId(values[1]), AssetId(values[2]), Amount(values[3].toLong())),
            values[4],
            Instant.parse(values[5]),
        )
    runFundingClient(config, command, structured)
}

internal fun runFundingClient(
    config: DevelopmentFundingSettings,
    command: DevelopmentBalanceCommandPayload,
    structured: Boolean,
) {
    val driver =
        if (structured) {
            Files.createDirectory(config.runRoot)
            MediaDriver.launch(
                MediaDriver
                    .Context()
                    .aeronDirectoryName(config.driverDirectory)
                    .dirDeleteOnStart(false)
                    .dirDeleteOnShutdown(false)
                    .threadingMode(ThreadingMode.SHARED)
                    .sharedIdleStrategy(SleepingMillisIdleStrategy(1)),
            )
        } else {
            null
        }
    try {
        val client =
            try {
                DevelopmentFundingClient(config)
            } catch (error: AeronException) {
                println("UNCONFIRMED transportAccepted=false 연결 문제: ${error.message}")
                throw IllegalStateException("미지급으로 단정하지 마세요. 같은 준비 ID와 원본으로 재확인해야 합니다", error)
            }
        client.use {
            when (
                val outcome =
                    client.request(command) {
                        if (structured) {
                            FundingEventLog.write(
                                mapOf(
                                    "kind" to "TRANSPORT_ACCEPTED",
                                    "runId" to config.runId,
                                    "preparationId" to command.opening.preparationId,
                                ),
                            )
                        } else {
                            println("TRANSPORT_ACCEPTED 전송 수용 · 결과 대기. 아직 지급 완료를 확인하지 못했습니다")
                        }
                    }
            ) {
                is FundingRequestOutcome.Confirmed -> {
                    if (structured) {
                        FundingEventLog.write(
                            mapOf(
                                "kind" to "RESULT_RECEIVED",
                                "runId" to config.runId,
                                "result" to FundingResultFields.funding(outcome.result),
                            ),
                        )
                    } else {
                        println("RESULT_RECEIVED ${outcome.result}")
                    }
                }

                is FundingRequestOutcome.Unconfirmed -> {
                    println("UNCONFIRMED transportAccepted=${outcome.transportAccepted} ${outcome.reason}")
                    throw IllegalStateException("미지급으로 단정하지 마세요. 같은 준비 ID로 재확인해야 합니다")
                }
            }
        }
    } finally {
        driver?.close()
    }
}
