package com.exchange.core.api.trading.infrastructure.aeron.cli

import com.exchange.core.api.market.infrastructure.configuration.MarketSettingsLoader
import com.exchange.core.api.trading.infrastructure.aeron.settings.DevelopmentFundingSettings
import com.exchange.core.api.trading.infrastructure.aeron.settings.developmentClusterSettings
import com.exchange.core.api.trading.infrastructure.codec.admission.AdmissionCommandPayload
import com.exchange.core.common.MarketId
import com.exchange.core.common.OrderId
import com.exchange.core.common.Price
import com.exchange.core.common.Quantity
import com.exchange.core.common.UserId
import com.exchange.core.order.OrderAdmissionInput
import com.exchange.core.order.OrderType
import com.exchange.core.order.Side
import com.exchange.core.order.TimeInForce
import io.aeron.driver.MediaDriver
import io.aeron.driver.ThreadingMode
import io.aeron.exceptions.AeronException
import org.agrona.concurrent.SleepingMillisIdleStrategy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

internal object DevelopmentOrderCommand {
    fun run(
        args: Array<String>,
        environment: Map<String, String> = System.getenv(),
    ) {
        val (config, command, structured) = parse(args, environment)
        val driver = if (structured) launchDriver(config) else null
        try {
            val client =
                try {
                    DevelopmentOrderClient(config)
                } catch (error: AeronException) {
                    val reason = "연결 문제: ${error.message}"
                    if (structured) {
                        writeEvent(config, command, "UNCONFIRMED", mapOf("transportAccepted" to false, "reason" to reason))
                    } else {
                        println("UNCONFIRMED transportAccepted=false $reason")
                    }
                    throw IllegalStateException("미접수로 단정하지 마세요. 같은 사용자·요청 ID와 주문 원본으로 재확인해야 합니다", error)
                }
            client.use {
                when (
                    val outcome =
                        it.request(command) {
                            if (structured) {
                                writeEvent(config, command, "TRANSPORT_ACCEPTED")
                            } else {
                                println("TRANSPORT_ACCEPTED 결과 대기")
                            }
                        }
                ) {
                    is OrderRequestOutcome.Confirmed -> {
                        if (structured) {
                            writeEvent(config, command, "RESULT_RECEIVED", mapOf("result" to FundingResultFields.admission(outcome.result)))
                        } else {
                            println("RESULT_RECEIVED ${outcome.result}")
                            println("접수 결과이며 체결·정산 완료가 아닙니다")
                        }
                    }

                    is OrderRequestOutcome.Unconfirmed -> {
                        if (structured) {
                            writeEvent(
                                config,
                                command,
                                "UNCONFIRMED",
                                mapOf("transportAccepted" to outcome.transportAccepted, "reason" to outcome.reason),
                            )
                        } else {
                            println("UNCONFIRMED transportAccepted=${outcome.transportAccepted} ${outcome.reason}")
                        }
                        throw IllegalStateException("미접수로 단정하지 마세요. 같은 사용자·요청 ID와 주문 원본으로 재확인해야 합니다")
                    }
                }
            }
        } finally {
            driver?.close()
        }
    }

    fun parse(
        args: Array<String>,
        environment: Map<String, String>,
    ): DevelopmentOrderInvocation {
        val marketOption = args.indexOf("--market")
        val selectedMarket =
            if (marketOption >= 0) {
                require(marketOption == args.size - 2 && args.count { it == "--market" } == 1) { "--market 마켓ID는 맨 끝에 한 번만 지정합니다" }
                args.last().also { require(it.isNotBlank() && !it.startsWith("--")) { "--market 뒤에 마켓 ID가 필요합니다" } }
            } else {
                null
            }
        val positional = if (marketOption >= 0) args.take(marketOption) else args.toList()
        val structured = positional.firstOrNull() == "--cluster-env"
        require((structured && positional.size in 9..10) || (!structured && positional.size in 10..11)) {
            "사용법: 노드루트 기준포트 요청ID 사용자 주문ID BUY|SELL 가격최소단위 수량최소단위 원장ID 업무Instant [수수료정책버전] [--market 마켓ID] 또는 --cluster-env 요청ID 사용자 주문ID BUY|SELL 가격최소단위 수량최소단위 원장ID 업무Instant [수수료정책버전] [--market 마켓ID]"
        }
        require(positional.drop(if (structured) 1 else 0).none { it.startsWith("--") }) { "지원하지 않는 옵션 또는 옵션 위치입니다" }
        val config =
            if (structured) {
                developmentClusterSettings(environment)
            } else {
                DevelopmentFundingSettings(Path.of(positional[0]), positional[1].toInt(), markets = MarketSettingsLoader.load(environment))
            }
        val context =
            if (selectedMarket == null) {
                requireNotNull(config.markets.all().singleOrNull()) { "마켓이 여러 개입니다. --market으로 등록된 마켓을 선택하세요" }
            } else {
                requireNotNull(config.markets[MarketId(selectedMarket)]) { "등록되지 않은 마켓입니다: $selectedMarket. --market으로 등록된 마켓을 선택하세요" }
            }
        val values = positional.drop(if (structured) 1 else 2)
        val feePolicy =
            if (values.size == 9) {
                val version = values[8].toLongOrNull()
                require(version != null && version > 0) { "수수료 정책 버전은 양수 Long이어야 합니다" }
                context.feePolicySnapshot.copy(scheduleVersion = version)
            } else {
                context.feePolicySnapshot
            }
        val command =
            AdmissionCommandPayload(
                values[0],
                OrderAdmissionInput(
                    context.market.marketId,
                    OrderId(values[2]),
                    UserId(values[1]),
                    Side.valueOf(values[3]),
                    OrderType.LIMIT,
                    TimeInForce.GTC,
                    Price(values[4].toLong()),
                    Quantity(values[5].toLong()),
                ),
                context.market,
                feePolicy,
                values[6],
                Instant.parse(values[7]),
            )
        return DevelopmentOrderInvocation(config, command, structured)
    }

    /** 환경 기반 클라이언트는 노드와 별도로 자기 Driver를 소유한다. */
    fun launchDriver(config: DevelopmentFundingSettings): MediaDriver {
        Files.createDirectory(config.runRoot)
        return MediaDriver.launch(
            MediaDriver
                .Context()
                .aeronDirectoryName(config.driverDirectory)
                .dirDeleteOnStart(false)
                .dirDeleteOnShutdown(false)
                .threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(SleepingMillisIdleStrategy(1)),
        )
    }

    fun writeEvent(
        config: DevelopmentFundingSettings,
        command: AdmissionCommandPayload,
        kind: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        FundingEventLog.write(
            mapOf(
                "kind" to kind,
                "runId" to config.runId,
                "inputKind" to "ORDER",
                "userId" to command.order.userId.value,
                "requestId" to command.requestId,
                "marketId" to command.order.marketId.value,
                "orderId" to command.order.orderId.value,
            ) + fields,
        )
    }
}
