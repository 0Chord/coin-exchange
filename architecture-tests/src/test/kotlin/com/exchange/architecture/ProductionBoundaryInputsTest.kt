package com.exchange.architecture

import com.exchange.architecture.policy.ProjectLayoutPolicy
import com.exchange.architecture.rules.ApplicationImplementationIndependence
import com.exchange.architecture.rules.HttpEntryBoundary
import com.exchange.architecture.rules.MatchingStateBoundary
import com.exchange.architecture.rules.NamingRules
import com.exchange.architecture.rules.PortContractIndependence
import com.exchange.architecture.support.HttpRole
import com.exchange.architecture.support.MainSourceRoot
import com.exchange.architecture.support.ProductionBoundaryInputs
import com.exchange.architecture.support.ProductionScope
import com.exchange.architecture.support.ProductionScopeImporter
import com.exchange.architecture.support.RoleClassifier
import com.exchange.architecture.support.ScopeImportResult
import com.exchange.architecture.support.ScopeProblem
import com.exchange.architecture.support.ScopeProblemCode
import com.exchange.architecture.support.SourcePlacement
import com.tngtech.archunit.base.DescribedPredicate
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 실제 운영 출력에 새 예제 출력을 더한다. 운영 소스·클래스 파일은 변경하지 않는다. */
class ProductionBoundaryInputsTest {
    @TempDir lateinit var directory: Path
    private val app = "com.exchange.core.api.order.application"
    private val http = "com.exchange.core.api.order.api"
    private val marketApp = "com.exchange.core.api.market.application"
    private val marketHttp = "com.exchange.core.api.market.api"
    private val marketStore = "$marketApp.port.MarketConfigurationStore"
    private val marketPersistence = "com.exchange.core.api.market.infrastructure.persistence"
    private val tradingApp = "com.exchange.core.api.trading.application"
    private val tradingHttp = "com.exchange.core.api.trading.api"
    private val tradingInfrastructure = "com.exchange.core.api.trading.infrastructure.aeron"

    private fun scope(
        vararg sources: Pair<String, String>,
        replacedTypes: Set<String> = emptySet(),
    ): ScopeImportResult {
        val outputs = ProductionScope.outputs()
        val extra = directory.resolve("classes")
        Files.createDirectories(extra)
        if (sources.isNotEmpty()) {
            val files =
                sources.map { (name, body) ->
                    source(name).also {
                        Files.createDirectories(it.parent)
                        Files.writeString(it, "package ${name.substringBeforeLast('.')};\n$body")
                    }
                }
            val classpath =
                System.getProperty("architecture.testRuntime") + File.pathSeparator +
                    outputs.flatMap { it.roots }.joinToString(File.pathSeparator)
            assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler().run(
                    null,
                    null,
                    null,
                    "-g",
                    "-classpath",
                    classpath,
                    "-d",
                    extra.toString(),
                    *files.map { it.toString() }.toTypedArray(),
                ),
            )
        }
        val fixtureRoots = mutableMapOf<String, Path>()
        Files.walk(extra).use { files ->
            files.filter(Files::isRegularFile).toList().forEach { file ->
                val relative = extra.relativize(file)
                val module = fixtureModule(relative.toString().replace(File.separatorChar, '.'))
                val root = fixtureRoots.getOrPut(module) { directory.resolve("fixtures-$module") }
                val destination = root.resolve(relative)
                Files.createDirectories(destination.parent)
                Files.move(file, destination)
            }
        }
        return ProductionScopeImporter().load(
            outputs.map {
                val fixtureRoot = fixtureRoots[it.module]
                if (fixtureRoot != null) {
                    val roots =
                        if (replacedTypes.isEmpty()) {
                            it.roots
                        } else {
                            it.roots.mapIndexed { index, original ->
                                val replacement = directory.resolve("production-$index")
                                Files.createDirectories(replacement)
                                Files.walk(original).use { files ->
                                    files.filter(Files::isRegularFile).forEach { file ->
                                        val relative = original.relativize(file)
                                        val type = relative.toString().removeSuffix(".class").replace(File.separatorChar, '.')
                                        if (type !in replacedTypes) {
                                            val target = replacement.resolve(relative)
                                            Files.createDirectories(target.parent)
                                            Files.copy(file, target)
                                        }
                                    }
                                }
                                replacement
                            }
                        }
                    it.copy(roots = roots + listOf(fixtureRoot))
                } else {
                    it
                }
            },
            ProductionScope.expectations(),
            ProductionScope.nonProductionTargets(),
        )
    }

    private fun fixtureModule(type: String): String =
        when {
            type.startsWith("$app.") -> "app-order"
            type.startsWith("$marketApp.") -> "app-market"
            type.startsWith("$tradingApp.") -> "app-trading-query"
            type.startsWith("com.exchange.core.api.ledger.") -> "app-ledger"
            else -> "app-api"
        }

    private fun source(name: String) = directory.resolve("src/main/kotlin/${name.replace('.', '/')}.java")

    @Test fun `거래 HTTP는 유즈케이스와 공개 접수 원본 결과를 참조할 수 있다`() {
        val input =
            scope(
                "$tradingApp.InspectTradingUseCase" to
                    """
                    public class InspectTradingUseCase {
                        private $app.port.TradingOrderGateway gateway;
                        public java.util.concurrent.CompletableFuture<$app.model.TradingAdmissionResult> submit(
                            $app.model.TradingOrderSubmission submission
                        ) { return gateway.submit(submission); }
                    }
                    """.trimIndent(),
                "$tradingHttp.InspectTradingController" to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class InspectTradingController {
                        private $tradingApp.InspectTradingUseCase useCase;
                        public java.util.concurrent.CompletableFuture<$app.model.TradingAdmissionResult> submit(
                            $app.model.TradingOrderSubmission submission
                        ) { return useCase.submit(submission); }
                    }
                    """.trimIndent(),
            )
        val registration = ProductionBoundaryInputs.http(input)
        val httpResult = HttpEntryBoundary.inspect(input, registration)
        val application = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        val names = NamingRules.inspectTypes(input, ProjectLayoutPolicy.target, ProductionScope.requiredTypes.keys)
        assertTrue(httpResult.evaluated, httpResult.problems.toString())
        assertTrue(application.evaluated, application.problems.toString())
        assertTrue(names.evaluated, names.problems.toString())
        assertEquals(emptyList(), httpResult.violations)
        assertEquals(emptyList(), application.violations)
        assertEquals(emptyList(), names.violations)
        val contracts =
            setOf(
                "$app.model.TradingOrderSubmission",
                "$app.model.TradingAdmissionResult",
                "$app.model.BoundedTradingOrderSubmission",
                "$app.model.BoundedTradingCancellation",
                "$app.model.BoundedTradingResult",
            )
        assertTrue(contracts.all { it in registration.types.getValue(HttpRole.DATA) })
        assertTrue(contracts.all { it in application.applicationTypes })
        assertTrue("$tradingHttp.query.OrderQueryController" in httpResult.apiTypes)
        assertTrue("$tradingHttp.BoundedTradingOrderController" in httpResult.apiTypes)
        assertTrue("$tradingHttp.InspectTradingController" in httpResult.apiTypes)
        assertTrue("$app.SubmitTradingOrderUseCase" in application.applicationTypes)
        assertTrue("$app.BoundedTradingOrderUseCase" in application.applicationTypes)
        assertTrue("$tradingApp.InspectTradingUseCase" in application.applicationTypes)
    }

    @Test fun `거래 HTTP의 JDBC 전송 포트 인프라 내부 업무 직접 참조는 거절한다`() {
        val origin = "$tradingHttp.BypassTradingController"
        val targets =
            setOf(
                "java.sql.Connection",
                "$app.port.TradingOrderGateway",
                "$tradingInfrastructure.gateway.AeronOrderGateway",
                "$tradingApp.InternalTradingWork",
            )
        val input =
            scope(
                "$tradingApp.InternalTradingWork" to "public class InternalTradingWork {}",
                origin to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class BypassTradingController {
                        private java.sql.Connection connection;
                        private $app.port.TradingOrderGateway gateway;
                        private $tradingInfrastructure.gateway.AeronOrderGateway implementation;
                        private $tradingApp.InternalTradingWork work;
                    }
                    """.trimIndent(),
            )
        val result = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(
            targets,
            result.violations
                .filter { it.originType == origin }
                .map { it.targetType }
                .toSet(),
        )
    }

    @Test fun `거래 유즈케이스의 JDBC와 Aeron 구현 직접 참조는 거절한다`() {
        val origin = "$tradingApp.DirectTradingUseCase"
        val input =
            scope(
                origin to
                    """
                    public class DirectTradingUseCase {
                        private java.sql.Connection connection;
                        private $tradingInfrastructure.gateway.AeronOrderGateway implementation;
                    }
                    """.trimIndent(),
            )
        val result = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(origin in result.applicationTypes)
        assertEquals(
            setOf("java.sql.Connection", "$tradingInfrastructure.gateway.AeronOrderGateway"),
            result.violations
                .filter { it.originType == origin }
                .map { it.targetType }
                .toSet(),
        )
    }

    @Test fun `거래 유즈케이스는 계산기를 참조할 수 있지만 실행 상태를 직접 소유할 수 없다`() {
        val origin = "$tradingApp.DirectTradingStateUseCase"
        val runtime = "com.exchange.core.trading.runtime"
        val input =
            scope(
                origin to
                    """
                    public class DirectTradingStateUseCase {
                        private $runtime.TradingState trading;
                        private $runtime.OrderAdmissionState admission;
                        private com.exchange.core.trading.admission.OrderAdmissionCalculator calculator;
                    }
                    """.trimIndent(),
            )
        val stateOwners = setOf("$runtime.TradingState", "$runtime.OrderAdmissionState")
        val classified = RoleClassifier.classify(input.classesByModule, ProductionScope.roles)
        assertTrue(classified.roles.pureDomain.containsAll(stateOwners))
        val result = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(origin in result.applicationTypes)
        assertEquals(
            stateOwners,
            result.violations
                .filter { it.originType == origin }
                .map { it.targetType }
                .toSet(),
        )
    }

    @Test fun `HTTP 공개 거래 원본 안에 숨긴 JDBC 의존도 application 검사에서 거절한다`() {
        val contract = "$app.model.TradingOrderSubmission"
        val input =
            scope(
                contract to
                    """
                    public class TradingOrderSubmission {
                        private java.sql.Connection connection;
                        public String getRequestId() { return "R1"; }
                        public com.exchange.core.trading.admission.OrderAdmissionInput getOrder() { return null; }
                    }
                    """.trimIndent(),
                replacedTypes = setOf(contract),
            )
        val registration = ProductionBoundaryInputs.http(input)
        assertTrue(contract in registration.types.getValue(HttpRole.DATA))
        val result = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(contract in result.applicationTypes)
        assertEquals(
            setOf("java.sql.Connection"),
            result.violations
                .filter { it.originType == contract }
                .map { it.targetType }
                .toSet(),
        )
    }

    @Test fun `마켓 HTTP는 유즈케이스와 공개 결과를 사용하고 유즈케이스는 저장 포트만 참조한다`() {
        val input =
            scope(
                "$marketApp.InspectMarketUseCase" to
                    """
                    public class InspectMarketUseCase {
                        private $marketStore store;
                        public $marketApp.model.MarketConfigurationRelease find(long version) { return store.find(version); }
                    }
                    """.trimIndent(),
                "$marketHttp.InspectMarketController" to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class InspectMarketController {
                        private $marketApp.InspectMarketUseCase useCase;
                        public String find(long version) { return useCase.find(version).getSha256(); }
                    }
                    """.trimIndent(),
            )
        val httpResult = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        val application = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        val names = NamingRules.inspectTypes(input, ProjectLayoutPolicy.target, ProductionScope.requiredTypes.keys)
        assertTrue(httpResult.evaluated, httpResult.problems.toString())
        assertTrue(application.evaluated, application.problems.toString())
        assertTrue(names.evaluated, names.problems.toString())
        assertEquals(emptyList(), httpResult.violations)
        assertEquals(emptyList(), application.violations)
        assertEquals(emptyList(), names.violations)
        assertTrue("$marketHttp.MarketConfigurationController" in httpResult.apiTypes)
        assertTrue("$marketApp.MarketConfigurationUseCase" in application.applicationTypes)
        assertTrue("$marketHttp.InspectMarketController" in httpResult.apiTypes)
        assertTrue("$marketApp.InspectMarketUseCase" in application.applicationTypes)
    }

    @Test fun `마켓 HTTP의 저장 포트 구현 내부 업무 직접 참조는 거절한다`() {
        val origin = "$marketHttp.BypassMarketController"
        val targets =
            setOf(marketStore, "$marketPersistence.PostgresMarketConfigurationStore", "$marketApp.InternalMarketWork")
        val input =
            scope(
                "$marketApp.InternalMarketWork" to "public class InternalMarketWork {}",
                origin to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class BypassMarketController {
                        private $marketStore store;
                        private $marketPersistence.PostgresMarketConfigurationStore implementation;
                        private $marketApp.InternalMarketWork work;
                    }
                    """.trimIndent(),
            )
        val result = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(
            targets,
            result.violations
                .filter { it.originType == origin }
                .map { it.targetType }
                .toSet(),
        )
    }

    @Test fun `마켓 유즈케이스의 JDBC와 저장 구현 직접 참조는 거절한다`() {
        val origin = "$marketApp.DirectMarketUseCase"
        val input =
            scope(
                origin to
                    """
                    public class DirectMarketUseCase {
                        private java.sql.Connection connection;
                        private $marketPersistence.PostgresMarketConfigurationStore implementation;
                    }
                    """.trimIndent(),
            )
        val result = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(
            setOf("java.sql.Connection", "$marketPersistence.PostgresMarketConfigurationStore"),
            result.violations
                .filter { it.originType == origin }
                .map { it.targetType }
                .toSet(),
        )
    }

    @Test fun `HTTP가 읽는 마켓 결과와 오류도 application 기술 의존 검사에서 빠지지 않는다`() {
        val contracts =
            setOf("Registration", "Release", "Summary", "Error", "Exception").map { "$marketApp.model.MarketConfiguration$it" }.toSet()
        val input = scope()
        val httpRegistration = ProductionBoundaryInputs.http(input)
        val application = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(contracts.all { it in httpRegistration.types.getValue(HttpRole.DATA) })
        assertTrue(application.evaluated, application.problems.toString())
        assertTrue(contracts.all { it in application.applicationTypes })
    }

    @Test fun `HTTP 공개 마켓 결과 안에 숨긴 JDBC 의존을 실제 바이트코드로 거절한다`() {
        val contract = "$marketApp.model.MarketConfigurationRegistration"
        val input =
            scope(
                contract to
                    """
                    public class MarketConfigurationRegistration {
                        private java.sql.Connection connection;
                        public long getConfigVersion() { return 1L; }
                        public String getSha256() { return "hash"; }
                    }
                    """.trimIndent(),
                replacedTypes = setOf(contract),
            )
        val httpRegistration = ProductionBoundaryInputs.http(input)
        assertTrue(contract in httpRegistration.types.getValue(HttpRole.DATA))
        val result = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(contract in result.applicationTypes)
        assertEquals(
            setOf("java.sql.Connection"),
            result.violations
                .filter { it.originType == contract }
                .map { it.targetType }
                .toSet(),
        )
    }

    @Test fun `마켓과 주문 조회 저장 포트 공개 계약을 ARCH06으로 검사한다`() {
        val result =
            PortContractIndependence.inspect(
                scope(),
                ProductionScope.roles.externalPorts,
                ProductionScope.persistenceTypes,
                ProductionScope.expectations().projectPackagePrefixes,
            )
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(marketStore in ProductionScope.roles.externalPorts)
        assertTrue("$tradingApp.port.OrderQueryStore" in result.ports)
        assertEquals(emptyList(), result.violations)
    }

    @Test fun `ledger UseCase를 실제 application과 명명 검사에 포함하고 기술 구현 직접 참조를 거절한다`() {
        val pkg = "com.exchange.core.api.ledger.application"
        val extra = "$pkg.DirectLedgerUseCase"
        val input =
            scope(
                extra to
                    "public class DirectLedgerUseCase { private com.exchange.core.api.ledger.infrastructure.persistence.PostgresBalanceStore store; }",
            )
        val result = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(extra in result.applicationTypes)
        assertTrue(result.violations.any { it.originType == extra && it.targetType.endsWith("PostgresBalanceStore") })
        val names = NamingRules.inspectTypes(input, ProjectLayoutPolicy.target, ProductionScope.requiredTypes.keys)
        assertTrue(names.evaluated, names.problems.toString())
        assertTrue(names.violations.none { it.subject == "$pkg.PrepareDevelopmentBalanceUseCase" || it.subject == extra })
    }

    @Test fun `개시 저장 포트 공개 계약은 실제 ARCH06 대상이다`() {
        val result =
            PortContractIndependence.inspect(
                scope(),
                ProductionScope.roles.externalPorts,
                ProductionScope.persistenceTypes,
                ProductionScope.expectations().projectPackagePrefixes,
            )
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue("com.exchange.core.api.ledger.application.port.DevelopmentBalanceStore" in ProductionScope.roles.externalPorts)
        assertEquals(emptyList(), result.violations)
    }

    @Test fun `매칭 접근은 업무의 processor 계약과 허용 config의 구현 참조를 통과시킨다`() {
        val input =
            scope(
                "$app.QueuedMatchingWorker" to
                    "public class QueuedMatchingWorker { private com.exchange.core.matching.processor.MarketCommandProcessor processor; }",
                "com.exchange.core.api.config.ExtraMatchingConfiguration" to
                    """
                    @org.springframework.context.annotation.Configuration
                    public class ExtraMatchingConfiguration {
                        private com.exchange.core.matching.processor.InMemoryMarketCommandProcessor processor;
                    }
                    """.trimIndent(),
            )
        val result = MatchingStateBoundary.inspect(input)
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(emptyList(), result.violations)
        assertEquals(
            input.classesByModule
                .filterKeys { it.startsWith("app-") }
                .values
                .flatten()
                .map { it.name }
                .toSet(),
            result.checkedTypes,
        )
        assertTrue("$app.QueuedMatchingWorker" in result.checkedTypes)
    }

    @Test fun `매칭 접근은 새 업무의 엔진 내부 주문과 실행기 구현 직접 참조를 거절한다`() {
        val targets =
            listOf(
                "com.exchange.core.matching.engine.MatchingEngine",
                "com.exchange.core.matching.engine.MarketState",
                "com.exchange.core.matching.book.BookOrder",
                "com.exchange.core.matching.book.PriceLevel",
                "com.exchange.core.matching.book.OrderBook",
                "com.exchange.core.matching.processor.InMemoryMarketCommandProcessor",
            )
        val fields = targets.mapIndexed { i, target -> "private $target value$i;" }.joinToString("\n")
        val origin = "$app.DirectMatchingWorker"
        val input = scope(origin to "public class DirectMatchingWorker {\n$fields\n}")
        val result = MatchingStateBoundary.inspect(input)
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(targets.map { origin to it }.toSet(), result.violations.map { it.originType to it.targetType }.toSet())
        assertTrue(result.violations.all { it.ruleId == "ARCH-07" && it.sourceFile == "DirectMatchingWorker.java" })
    }

    @Test fun `매칭 접근의 엔진 직접 호출은 확인 가능한 실제 소스 행을 남긴다`() {
        val origin = "$app.DirectEngineCaller"
        val input =
            scope(
                origin to
                    """
                    public class DirectEngineCaller {
                        public void run(com.exchange.core.matching.command.MatchingCommand command) {
                            new com.exchange.core.matching.engine.MatchingEngine().process(command);
                        }
                    }
                    """.trimIndent(),
            )
        val result = MatchingStateBoundary.inspect(input)
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(
            result.violations.any {
                it.originType == origin && it.targetType == "com.exchange.core.matching.engine.MatchingEngine" &&
                    it.description.contains("process(") && it.lineNumber != null && it.lineNumber > 0
            },
            result.violations.toString(),
        )
    }

    @Test fun `매칭 접근은 config에서도 엔진과 내부 주문 직접 참조를 허용하지 않는다`() {
        val origin = "com.exchange.core.api.config.EngineConfiguration"
        val input =
            scope(
                origin to
                    """
                    @org.springframework.context.annotation.Configuration
                    public class EngineConfiguration {
                        private com.exchange.core.matching.engine.MatchingEngine engine;
                        private com.exchange.core.matching.book.OrderBook book;
                    }
                    """.trimIndent(),
            )
        val result = MatchingStateBoundary.inspect(input)
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(
            setOf("com.exchange.core.matching.engine.MatchingEngine", "com.exchange.core.matching.book.OrderBook"),
            result.violations
                .map {
                    it.targetType
                }.toSet(),
        )
    }

    @Test fun `매칭 접근의 구현 예외는 정확한 config 위치와 Configuration 선언을 모두 요구한다`() {
        val target = "com.exchange.core.matching.processor.InMemoryMarketCommandProcessor"
        val origins =
            listOf(
                "$app.FakeConfiguration",
                "com.exchange.core.api.config.PlainConfiguration",
                "com.exchange.core.api.config.extra.NestedConfiguration",
            )
        val input =
            scope(
                origins[0] to
                    "@org.springframework.context.annotation.Configuration public class FakeConfiguration { private $target value; }",
                origins[1] to "public class PlainConfiguration { private $target value; }",
                origins[2] to
                    "@org.springframework.context.annotation.Configuration public class NestedConfiguration { private $target value; }",
            )
        val result = MatchingStateBoundary.inspect(input)
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(origins.map { it to target }.toSet(), result.violations.map { it.originType to it.targetType }.toSet())
    }

    @Test fun `매칭 접근은 빠진 운영 모듈과 수집 오류를 위반 없는 통과로 바꾸지 않는다`() {
        val input = scope()
        val missing = input.copy(classesByModule = input.classesByModule - "app-api")
        val existingProblem = ScopeProblem(ScopeProblemCode.READ_FAILURE, "damaged.class")
        for (bad in listOf(missing, input.copy(problems = listOf(existingProblem)))) {
            val result = MatchingStateBoundary.inspect(bad)
            assertTrue(!result.evaluated)
            assertTrue(result.problems.isNotEmpty())
            assertEquals(emptyList(), result.violations)
            assertEquals(emptySet(), result.checkedTypes)
            if (bad.problems.isNotEmpty()) assertTrue(existingProblem in result.problems)
        }
    }

    @Test fun `매칭 접근 대상 코드가 실제 출력에서 빠지면 준비 오류로 중단한다`() {
        val outputs = ProductionScope.outputs().filterNot { it.module == "app-api" }
        val input = ProductionScopeImporter().load(outputs, ProductionScope.expectations(), ProductionScope.nonProductionTargets())
        val result = MatchingStateBoundary.inspect(input)
        assertTrue(!result.evaluated)
        assertTrue(result.problems.any { it.code == ScopeProblemCode.MISSING_MODULE && it.subject == "app-api" })
        assertEquals(emptyList(), result.violations)
    }

    @Test fun `매칭 접근 금지는 이름과 무관하게 HTTP 보조 코드에도 적용한다`() {
        val origin = "$http.LocalMatchingMapper"
        val input = scope(origin to "public class LocalMatchingMapper { private com.exchange.core.matching.engine.MatchingEngine engine; }")
        val result = MatchingStateBoundary.inspect(input)
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(
            setOf(origin to "com.exchange.core.matching.engine.MatchingEngine"),
            result.violations.map { it.originType to it.targetType }.toSet(),
        )
    }

    @Test fun `전체 운영 HTTP와 application을 기존 검사에 연결한다`() {
        val input = scope()
        val http = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        val application = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(http.evaluated, http.problems.toString())
        assertTrue(application.evaluated, application.problems.toString())
        assertEquals(emptyList(), http.violations)
        assertEquals(emptyList(), application.violations)
        assertTrue("com.exchange.core.api.order.api.MatchingEventResponseMapper" in http.apiTypes)
        assertTrue("$app.OrderFundingService" in application.applicationTypes)
        assertTrue(application.configurationTypes.isNotEmpty())
    }

    @Test fun `시세 WebSocket과 HTTP는 같은 공개 조회만 호출하고 변환기에는 진입 권한이 없다`() {
        val input = scope()
        val roles = ProductionBoundaryInputs.http(input).types
        val api = "com.exchange.core.api.marketdata.api"
        val handler = "$api.websocket.MarketDataWebSocketHandler"
        val controller = "$api.PublicMarketDataController"
        val entries = roles.getValue(HttpRole.CONTROLLER).filter { it.startsWith("$api.") }
        assertEquals(setOf(handler, controller), entries.toSet())
        val classes = input.classesByModule.getValue("app-api")
        val publicQueries = "com.exchange.core.api.marketdata.application.PublicMarketDataUseCase"
        for (entry in entries) {
            val owners = classes.filter { it.name == entry || it.name.startsWith("$entry$") }
            val dependencies =
                owners
                    .flatMap { it.directDependenciesFromSelf }
                    .map { it.targetClass.name }
                    .intersect(roles.getValue(HttpRole.USE_CASE))
            assertEquals(setOf(publicQueries), dependencies, entry)
            val queries =
                owners
                    .flatMap { it.methodCallsFromSelf }
                    .filter { it.target.owner.name == publicQueries }
                    .map { it.target.name }
                    .toSet()
            val expected =
                if (entry == handler) {
                    setOf("access", "orderBook", "candles")
                } else {
                    setOf("catalog", "latestTrade", "orderBook", "candles")
                }
            assertTrue(queries.containsAll(expected), "$entry expected $expected, called $queries")
        }
        assertTrue(roles.getValue(HttpRole.CONVERSION).any { it.startsWith("$api.websocket.") })
    }

    @Test fun `새 Controller와 UseCase는 이름 등록 없이 포함한다`() {
        val input =
            scope(
                "$app.AmendOrderUseCase" to "public class AmendOrderUseCase { public void amend() {} }",
                "$http.AmendOrderController" to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class AmendOrderController {
                        private $app.AmendOrderUseCase useCase;
                        public void amend() { useCase.amend(); }
                    }
                    """.trimIndent(),
            )
        val h = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        val a = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(h.evaluated, h.problems.toString())
        assertTrue(a.evaluated, a.problems.toString())
        assertTrue("$http.AmendOrderController" in h.apiTypes)
        assertTrue("$app.AmendOrderUseCase" in a.applicationTypes)
        assertEquals(emptyList(), h.violations)
        assertEquals(emptyList(), a.violations)
    }

    @Test fun `HTTP는 짝이 있는 UseCase 인터페이스를 호출하고 구체 구현에는 직접 의존할 수 없다`() {
        val useCase = "$app.LookupOrderUseCase"
        val implementation = "${useCase}Impl"
        val directController = "$http.DirectLookupOrderController"
        val input =
            scope(
                useCase to "public interface LookupOrderUseCase { void lookup(); }",
                implementation to
                    "public class LookupOrderUseCaseImpl implements LookupOrderUseCase { public void lookup() {} }",
                "$http.LookupOrderController" to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class LookupOrderController {
                        private $useCase useCase;
                        public void lookup() { useCase.lookup(); }
                    }
                    """.trimIndent(),
                directController to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class DirectLookupOrderController { private $implementation useCase; }
                    """.trimIndent(),
            )
        val http = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        val application = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(http.evaluated, http.problems.toString())
        assertTrue(application.evaluated, application.problems.toString())
        assertEquals(setOf(directController to implementation), http.violations.map { it.originType to it.targetType }.toSet())
        assertTrue(setOf(useCase, implementation).all { it in application.applicationTypes })
        assertEquals(emptyList(), application.violations)
    }

    @Test fun `일반 OrderManager도 application 금지 구현 참조를 검사한다`() {
        val target = "com.exchange.core.api.ledger.infrastructure.persistence.PostgresBalanceStore"
        val input = scope("$app.OrderManager" to "public class OrderManager { private $target store; }")
        val result = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue("$app.OrderManager" in result.applicationTypes)
        assertTrue(result.violations.any { it.originType == "$app.OrderManager" && it.targetType == target }, result.toString())
    }

    @Test fun `HTTP에서 순수 도메인 엔진을 데이터로 허용하지 않는다`() {
        val target = "com.exchange.core.matching.engine.MatchingEngine"
        val input =
            scope(
                "$http.EngineController" to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class EngineController { private $target engine; }
                    """.trimIndent(),
            )
        val result = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        assertTrue(result.evaluated, result.problems.toString())
        assertTrue(result.violations.any { it.originType == "$http.EngineController" && it.targetType == target }, result.toString())
    }

    @Test fun `UseCase는 잔고 포트와 실행기 계약을 사용하고 config는 구현을 조립한다`() {
        val input =
            scope(
                "$app.ReserveOrderUseCase" to
                    """
                    public class ReserveOrderUseCase {
                        private com.exchange.core.api.ledger.application.port.BalanceStore balance;
                        private com.exchange.core.matching.processor.MarketCommandProcessor processor;
                    }
                    """.trimIndent(),
            )
        val r = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(r.evaluated, r.problems.toString())
        assertEquals(emptyList(), r.violations)
        assertTrue("$app.ReserveOrderUseCase" in r.applicationTypes)
        assertTrue("com.exchange.core.api.config.BoundedTradingGatewayConfig" in r.configurationTypes)
        assertTrue("com.exchange.core.api.config.OrderQueryConfig" in r.configurationTypes)
    }

    @Test fun `Controller가 예약 협력자 조율자 저장 발행 포트와 구현을 직접 참조하면 위반이다`() {
        val targets =
            listOf(
                "$app.OrderFundingService",
                "com.exchange.core.api.matching.application.MatchingCoordinator",
                "com.exchange.core.api.ledger.application.port.BalanceStore",
                "com.exchange.core.api.matching.application.port.MatchingEventStore",
                "com.exchange.core.api.matching.application.port.MatchingEventPublisher",
                "com.exchange.core.api.matching.infrastructure.persistence.JpaMatchingEventStore",
            )
        val fields = targets.mapIndexed { i, name -> "private $name value$i;" }.joinToString("\n")
        val input =
            scope(
                "$http.BypassController" to
                    """
                    @org.springframework.web.bind.annotation.RestController
                    public class BypassController { $fields }
                    """.trimIndent(),
            )
        val r = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        assertTrue(r.evaluated, r.problems.toString())
        assertTrue(
            r.violations
                .filter { it.originType == "$http.BypassController" }
                .map { it.targetType }
                .containsAll(targets),
            r.toString(),
        )
    }

    @Test fun `새 HTTP 변환 보조 코드도 저장 포트 우회를 검사한다`() {
        val input =
            scope(
                "$http.InvalidMapper" to
                    """
                    public class InvalidMapper {
                        public static com.exchange.core.api.ledger.application.port.BalanceStore map(com.exchange.core.api.ledger.application.port.BalanceStore store) { return store; }
                    }
                    """.trimIndent(),
            )
        val r = HttpEntryBoundary.inspect(input, ProductionBoundaryInputs.http(input))
        assertTrue(r.evaluated, r.problems.toString())
        assertTrue("$http.InvalidMapper" in r.apiTypes)
        assertTrue(
            r.violations.any {
                it.originType == "$http.InvalidMapper" && it.targetType == "com.exchange.core.api.ledger.application.port.BalanceStore"
            },
            r.toString(),
        )
    }

    @Test fun `일반 OrderManager의 이름 자체는 거절하지 않는다`() {
        val input = scope("$app.OrderManager" to "public class OrderManager {}")
        val r = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        val names = NamingRules.inspectTypes(input, ProjectLayoutPolicy.target, ProductionScope.requiredTypes.keys)
        assertTrue(r.evaluated, r.problems.toString())
        assertTrue(names.evaluated, names.problems.toString())
        assertTrue("$app.OrderManager" in r.applicationTypes)
        assertEquals(emptyList(), r.violations)
        assertEquals(emptyList(), names.violations)
    }

    @Test fun `일반 업무 보조 코드의 HTTP 컨테이너 저장 모델 발행 구현 실행기 구현 의존을 금지한다`() {
        val targets =
            listOf(
                "org.springframework.http.ResponseEntity",
                "org.springframework.context.ApplicationContext",
                "com.exchange.core.api.matching.infrastructure.persistence.PersistentMatchingEventPublisher",
                "com.exchange.core.api.matching.infrastructure.persistence.MatchingEventRepository",
                "com.exchange.core.api.matching.infrastructure.persistence.MatchingEventEntity",
                "com.exchange.core.matching.processor.InMemoryMarketCommandProcessor",
            )
        val fields = targets.mapIndexed { i, name -> "private $name value$i;" }.joinToString("\n")
        val input = scope("$app.OrderManager" to "public class OrderManager { $fields }")
        val r = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(r.evaluated, r.problems.toString())
        assertTrue(
            r.violations
                .filter { it.originType == "$app.OrderManager" }
                .map { it.targetType }
                .containsAll(targets),
            r.toString(),
        )
    }

    @Test fun `UseCase로 개명한 포트 구현도 허용 역할로 숨기지 않는다`() {
        val input =
            scope(
                "$app.BadUseCase" to
                    """
                    public class BadUseCase implements com.exchange.core.api.matching.application.port.MatchingEventPublisher {
                        public void publish(java.util.List<? extends com.exchange.core.matching.event.MatchingEvent> events) {}
                    }
                    """.trimIndent(),
            )
        val r = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(!r.evaluated)
        assertTrue(
            r.problems.any { it.code == ScopeProblemCode.CONFLICTING_APPLICATION_ROLE && it.subject == "$app.BadUseCase" },
            r.toString(),
        )
        assertEquals(emptyList(), r.violations)
    }

    @Test fun `핵심 진입점 하나라도 빠지면 HTTP와 application 모두 준비 실패다`() {
        val input = scope()
        ProductionBoundaryInputs.requiredTypes.forEach { missing ->
            val filtered =
                input.copy(
                    classesByModule =
                        input.classesByModule.mapValues { (_, classes) ->
                            classes.that(DescribedPredicate.describe("누락 사례") { it.name != missing })
                        },
                )
            val h = HttpEntryBoundary.inspect(filtered, ProductionBoundaryInputs.http(filtered))
            val a = ApplicationImplementationIndependence.inspect(filtered, ProductionBoundaryInputs.application(filtered))
            assertTrue(!h.evaluated && !a.evaluated, missing)
            assertTrue(h.problems.any { it.code == ScopeProblemCode.MISSING_ROLE_TYPE && it.subject == missing }, h.toString())
            assertTrue(a.problems.any { it.code == ScopeProblemCode.MISSING_ROLE_TYPE && it.subject == missing }, a.toString())
        }
    }

    @Test fun `업무에서 참조한 내부 포트 정의 누락은 통과가 아닌 미평가다`() {
        val missing = "com.exchange.core.api.ledger.application.port.BalanceStore"
        val input =
            scope().let { s ->
                s.copy(
                    classesByModule =
                        s.classesByModule.mapValues { (_, classes) ->
                            classes.that(DescribedPredicate.describe("참조 정의 누락") { it.name != missing })
                        },
                )
            }
        val r = ApplicationImplementationIndependence.inspect(input, ProductionBoundaryInputs.application(input))
        assertTrue(!r.evaluated)
        assertTrue(r.problems.any { it.code == ScopeProblemCode.UNRESOLVED_PROJECT_TYPE && it.subject == missing }, r.toString())
        assertEquals(emptyList(), r.violations)
        assertEquals(0, r.referenceCount)
    }

    @Test fun `옮긴 저장 발행 포트와 영속 모델의 정의 누락은 ARCH-06 미평가다`() {
        val input = scope()
        val missingCases =
            mapOf(
                "com.exchange.core.api.matching.application.port.MatchingEventStore" to "MISSING_PORT",
                "com.exchange.core.api.matching.application.port.MatchingEventPublisher" to "MISSING_PORT",
                marketStore to "MISSING_PORT",
                "com.exchange.core.api.matching.infrastructure.persistence.MatchingEventEntity" to "MISSING_PERSISTENCE_TYPE",
            )
        missingCases.forEach { (missing, code) ->
            val filtered =
                input.copy(
                    classesByModule =
                        input.classesByModule.mapValues { (_, classes) ->
                            classes.that(DescribedPredicate.describe("이동한 정의 누락") { it.name != missing })
                        },
                )
            val result =
                PortContractIndependence.inspect(
                    filtered,
                    ProductionScope.roles.externalPorts,
                    ProductionScope.persistenceTypes,
                    ProductionScope.expectations().projectPackagePrefixes,
                )
            assertTrue(!result.evaluated, missing)
            assertTrue(result.problems.any { it.code == code && it.subject == missing }, result.toString())
            assertEquals(emptyList(), result.violations)
            assertEquals(0, result.contractCount)
        }
    }

    @Test fun `최종 저장 폴더의 Controller는 원본 위치 허용과 Controller 위치 위반을 구분한다`() {
        val type = "com.exchange.core.api.ledger.infrastructure.persistence.MisplacedController"
        val input = scope(type to "@org.springframework.web.bind.annotation.RestController public class MisplacedController {}")
        val policy = ProjectLayoutPolicy.target
        val files =
            SourcePlacement
                .inspect(
                    listOf(MainSourceRoot("app-ledger", directory, "src/main/kotlin", setOf(source(type)))),
                    policy,
                    ProductionScope.requiredTypes.keys,
                ).result
        val names = NamingRules.inspectTypes(input, policy, ProductionScope.requiredTypes.keys)
        assertTrue(files.evaluated, files.problems.toString())
        assertEquals(emptyList(), files.violations)
        assertTrue(names.evaluated, names.problems.toString())
        assertEquals(
            setOf("module", "package"),
            names.violations
                .filter { it.subject == type }
                .map { it.item }
                .toSet(),
        )
    }

    @Test fun `원본과 package를 함께 네 옛 저장 폴더로 되돌려도 최종 정책은 거절한다`() {
        val oldFolders = listOf("order/persistence", "ledger/persistence", "matching/persistence", "matching/publish")
        val currentFolders =
            listOf(
                "order/infrastructure/persistence",
                "ledger/infrastructure/persistence",
                "matching/infrastructure/persistence",
                "matching/infrastructure/publish",
            )

        fun helper(
            folder: String,
            name: String = "LegacyHelper",
        ) = "com.exchange.core.api.${folder.replace('/', '.')}.$name"

        fun storageSource(name: String): Path {
            val area = name.removePrefix("com.exchange.core.api.").substringBefore('.')
            return directory.resolve("app-$area").resolve(directory.relativize(source(name)))
        }

        fun write(name: String) =
            storageSource(name).also {
                Files.createDirectories(it.parent)
                Files.writeString(it, "package ${name.substringBeforeLast('.')}; class ${name.substringAfterLast('.')} {}")
            }

        fun inspect(files: Set<Path>) =
            SourcePlacement
                .inspect(
                    files
                        .groupBy { file -> directory.relativize(file).first().toString() }
                        .map { (module, sources) -> MainSourceRoot(module, directory.resolve(module), "src/main/kotlin", sources.toSet()) },
                    ProjectLayoutPolicy.target,
                    ProductionScope.requiredTypes.keys,
                ).result

        val current = currentFolders.map { write(helper(it)) }.toSet()
        val normal = inspect(current)
        assertTrue(normal.evaluated, normal.problems.toString())
        assertEquals(emptyList(), normal.violations)
        assertEquals(current.map { it.toString() }.toSet(), normal.evaluatedFiles)

        val moved =
            currentFolders
                .zip(oldFolders)
                .map { (from, to) ->
                    val name = helper(to)
                    val destination = storageSource(name)
                    Files.createDirectories(destination.parent)
                    Files.move(storageSource(helper(from)), destination)
                    Files.writeString(destination, "package ${name.substringBeforeLast('.')}; class LegacyHelper {}")
                    destination
                }.toSet()
        val oldRoot = write(helper("order", "OldOrderHelper"))
        val invalidFiles = moved + setOf(oldRoot)
        val result = inspect(invalidFiles)
        assertTrue(result.evaluated, result.problems.toString())
        assertEquals(invalidFiles.map { it.toString() }.toSet(), result.evaluatedFiles)
        assertEquals(invalidFiles.map { it.toString() }.toSet(), result.violations.map { it.subject }.toSet())
        assertEquals(setOf("allowedFolder"), result.violations.map { it.item }.toSet())
        assertEquals(5, result.violations.size)
        assertEquals((oldFolders + "order").map { "com/exchange/core/api/$it" }.toSet(), result.violations.map { it.actual }.toSet())
    }
}
