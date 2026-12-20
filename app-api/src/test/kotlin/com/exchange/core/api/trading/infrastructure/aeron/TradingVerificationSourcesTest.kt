package com.exchange.core.api.trading.infrastructure.aeron

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TradingVerificationSourcesTest {
    @Test
    fun `분리된 전달 경로와 주문 결과 스키마를 시나리오 소스와 함께 기록한다`() {
        val project = Path.of(checkNotNull(System.getProperty("fundingProjectDirectory")))
        val scenario = "src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/DockerFundsOrderDeliveryTest.kt"
        val fingerprints = TradingVerificationSources(project).fingerprints(listOf(scenario))
        val engine = "../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron"
        val required =
            listOf(
                scenario,
                "src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/TradingVerificationSources.kt",
                "$engine/delivery/orders/FundsOrderDeliveryTransport.kt",
                "$engine/delivery/results/ResultReadQueue.kt",
                "src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/bootstrap/SplitTradingDeliveryTasks.kt",
                "../app-trading-protocol/src/main/proto/split_result_delivery.proto",
                "../app-trading-protocol/src/main/proto/split_order_delivery.proto",
            )
        for (name in required) {
            val hash = fingerprints.getValue(name)
            assertTrue(hash.matches(Regex("[0-9a-f]{64}")), name)
        }
    }

    @Test
    fun `새 파일과 변경 및 삭제를 감지하고 필수 파일이 없으면 거절한다`(
        @TempDir checkout: Path,
    ) {
        val project = checkout.resolve("app-api")
        val scenario = "src/test/kotlin/Control.kt"
        val files =
            listOf(
                "src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/TradingVerificationSources.kt",
                scenario,
                "src/main/kotlin/com/exchange/core/api/trading/infrastructure/Node.kt",
                "../app-trading-engine/src/main/kotlin/Engine.kt",
                "../app-trading-history/src/main/kotlin/History.kt",
                "../app-trading-recovery/src/main/kotlin/Recovery.kt",
                "../app-trading-protocol/src/main/kotlin/Command.kt",
                "../app-trading-protocol/src/main/proto/command.proto",
            )
        for (path in files) {
            val file = project.resolve(path).normalize()
            Files.createDirectories(file.parent)
            Files.writeString(file, path)
        }
        val sources = TradingVerificationSources(project)
        val before = sources.fingerprints(listOf(scenario))
        assertEquals(files.toSet(), before.keys)
        val newFile = project.resolve("../app-trading-engine/src/main/kotlin/Queue.kt")
        Files.writeString(newFile, "original")
        val added = sources.fingerprints(listOf(scenario))
        assertEquals(before.size + 1, added.size)
        Files.writeString(newFile, "updated")
        assertNotEquals(added, sources.fingerprints(listOf(scenario)))
        Files.delete(newFile)
        assertEquals(before, sources.fingerprints(listOf(scenario)))
        Files.delete(project.resolve(scenario))
        assertFailsWith<IllegalStateException> { sources.fingerprints(listOf(scenario)) }
    }
}
