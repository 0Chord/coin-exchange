package com.exchange.architecture

import com.exchange.architecture.support.GradleModuleInventory
import com.exchange.architecture.support.ModuleRegistration
import com.tngtech.archunit.core.importer.ClassFileImporter
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Gradle이 실제 목록·컴파일 출력을 전달했는지 확인한다. ARCH-01 준수 판정은 P01이 맡는다. */
class ProductionOutputWiringTest {
    @Test
    fun `W02 Gradle의 JVM 발견 목록과 운영 및 비운영 등록을 검사 경계로 전달한다`() {
        val inventory =
            GradleModuleInventory(
                discoveredModules = projectPaths("architecture.discoveredJvmProjects"),
                productionModules = projectPaths("architecture.registration.production"),
                nonProductionModules = projectPaths("architecture.registration.nonProduction"),
            )
        val outputProjects =
            System
                .getProperties()
                .stringPropertyNames()
                .filter { it.startsWith("architecture.outputs.") }
                .map { ":" + it.removePrefix("architecture.outputs.") }
                .toSet()
        assertEquals(outputProjects, inventory.productionModules)
        assertEquals(setOf(":architecture-tests", ":benchmark-jmh"), inventory.nonProductionModules)
        assertTrue(inventory.discoveredModules.containsAll(outputProjects + inventory.nonProductionModules))

        assertEquals(emptyList(), ModuleRegistration.inspect(inventory), "Every discovered JVM project must have an explicit role")
    }

    @Test
    fun `W01 모든 운영 모듈의 실제 main 출력을 컴파일해 전달한다`() {
        val required =
            mapOf(
                "domain-common" to "com.exchange.core.common.Amount",
                "domain-fee" to "com.exchange.core.fee.TradingFeeCalculator",
                "domain-market" to "com.exchange.core.market.MarketDefinition",
                "domain-market-data" to "com.exchange.core.marketdata.candle.CandleInterval",
                "domain-settlement" to "com.exchange.core.settlement.OrderSettlementCalculator",
                "domain-order" to "com.exchange.core.order.reservation.OrderReservation",
                "domain-ledger" to "com.exchange.core.ledger.balance.Balance",
                "domain-matching" to "com.exchange.core.matching.engine.MatchingEngine",
                "domain-trading" to "com.exchange.core.trading.admission.OrderAdmissionCalculator",
                "app-trading-protocol" to "com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec",
                "app-trading-history" to "com.exchange.core.api.trading.infrastructure.history.RocksDbTradingHistoryStore",
                "app-ledger" to "com.exchange.core.api.ledger.application.PrepareDevelopmentBalanceUseCase",
                "app-ledger-stream" to "com.exchange.core.api.ledger.stream.application.port.FundsLedgerPublisher",
                "app-market" to "com.exchange.core.api.market.application.MarketConfigurationUseCase",
                "app-market-data" to "com.exchange.core.api.marketdata.application.PublicMarketDataUseCase",
                "app-matching" to "com.exchange.core.api.matching.application.MatchingCoordinator",
                "app-order" to "com.exchange.core.api.order.application.SubmitOrderUseCase",
                "app-trading-engine" to "com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter",
                "app-trading-feed" to "com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker",
                "app-trading-gateway" to "com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronGateway",
                "app-trading-projection" to "com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore",
                "app-trading-query" to "com.exchange.core.api.trading.application.OrderQueryUseCase",
                "app-trading-recovery" to "com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRecoveryAuthority",
                "app-api" to "com.exchange.core.ExchangeCoreApplication",
            )
        val passedModules =
            System
                .getProperties()
                .stringPropertyNames()
                .filter { it.startsWith("architecture.outputs.") }
                .map { it.removePrefix("architecture.outputs.") }
                .toSet()
        assertEquals(required.keys, passedModules, "Use the exact production outputs of every production module")

        required.forEach { (module, representative) ->
            val roots =
                assertNotNull(System.getProperty("architecture.outputs.$module"))
                    .split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .map(Path::of)
            assertTrue(roots.isNotEmpty(), "$module: missing compiler output")
            assertTrue(
                roots.all { Files.isDirectory(it) && it.fileName.toString() == "main" },
                "$module: expected main class output: $roots",
            )
            val classes = ClassFileImporter().importPaths(roots)
            assertTrue(classes.any { it.name == representative }, "$module: cannot read $representative from $roots")
            assertTrue(classes.none { it.name.startsWith("com.exchange.architecture.") }, "$module: fixture contamination")
        }
    }

    private fun projectPaths(property: String): Set<String> =
        assertNotNull(System.getProperty(property), "Gradle must pass $property independently of compiled outputs")
            .split(',')
            .filter { it.isNotBlank() }
            .toSet()
            .also {
                assertTrue(it.isNotEmpty(), "$property must not be empty")
            }
}
