package com.exchange.architecture

import com.exchange.architecture.fixtures.naming.`Forged$Helper`
import com.exchange.architecture.fixtures.naming.ForgedKt
import com.exchange.architecture.fixtures.naming.NamedContainer
import com.exchange.architecture.fixtures.naming.NewHelper
import com.exchange.architecture.fixtures.naming.SubmitOrderUseCase
import com.exchange.architecture.fixtures.naming.UseCase
import com.exchange.architecture.policy.LayoutPolicyValidation
import com.exchange.architecture.policy.PortPlacementPolicy
import com.exchange.architecture.policy.ProjectLayoutPolicy
import com.exchange.architecture.rules.NamingRules
import com.exchange.architecture.support.AllowedSourceRoot
import com.exchange.architecture.support.BytecodeReader
import com.exchange.architecture.support.LayoutPolicy
import com.exchange.architecture.support.ModuleOutput
import com.exchange.architecture.support.ProductionScope
import com.exchange.architecture.support.ProductionScopeImporter
import com.exchange.architecture.support.ScopeExpectations
import com.exchange.architecture.support.ScopeImportResult
import com.exchange.architecture.support.ScopeProblem
import com.exchange.architecture.support.ScopeProblemCode
import com.exchange.architecture.support.fixtureOutput
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NamingPlacementScopeTest {
    @TempDir lateinit var root: Path
    private val policy = namingPolicy("order-application" to namingPkg)

    private fun inspect(
        s: ScopeImportResult,
        p: LayoutPolicy = policy,
    ) = NamingRules.inspectTypes(s, p, p.roots.map { it.module }.toSet())

    @Test fun `익명 로컬 synthetic 파일 운반 타입은 이름 검사만 제외한다`() {
        val anonymous = SubmitOrderUseCase().callback().javaClass

        class LocalUseCase
        val carrier = Class.forName("$namingPkg.NamedQuoteFunctions", false, javaClass.classLoader)
        val imported =
            namingScope(
                "app-api" to
                    listOf(
                        SubmitOrderUseCase::class.java,
                        SubmitOrderUseCase.Result::class.java,
                        SubmitOrderUseCase.Companion::class.java,
                        anonymous,
                        LocalUseCase::class.java,
                        carrier,
                    ),
            )
        val r = inspect(imported)
        r.assertReady()
        assertEquals(emptyList(), r.violations)
        assertEquals(setOf(SubmitOrderUseCase::class.java.name), r.evaluatedTypes)
        assertTrue(imported.classesByModule.getValue("app-api").any { it.name == anonymous.name })
        assertTrue(imported.classesByModule.getValue("app-api").any { it.name == carrier.name })
    }

    @Test fun `companion에는 소유자의 역할과 원본 연결을 요구하지 않는다`() {
        val r = namingInspect(policy, SubmitOrderUseCase.Companion::class.java)
        r.assertReady()
        assertEquals(emptyList(), r.violations)
        assertTrue(r.evaluatedTypes.isEmpty())
    }

    @Test fun `익명 또는 local이라는 문자열만으로 직접 선언 타입을 제외하지 않는다`() {
        val r = namingInspect(policy, ForgedKt::class.java, `Forged$Helper`::class.java)
        r.assertReady()
        assertTrue(r.evaluatedTypes.isEmpty())
        assertTrue(ClassFileImporter().importClasses(ForgedKt::class.java).all(NamingRules::namedDeclaration))
    }

    @Test fun `빈 전체 수집 빈 모듈 누락 모듈 중복 타입은 준비 오류를 유지한다`() {
        val normal = ClassFileImporter().importClasses(SubmitOrderUseCase::class.java)
        val cases =
            listOf(
                ScopeImportResult() to ScopeProblemCode.EMPTY_SCOPE,
                ScopeImportResult(mapOf("app-api" to ClassFileImporter().importClasses())) to ScopeProblemCode.EMPTY_MODULE,
                ScopeImportResult(mapOf("unknown" to normal)) to ScopeProblemCode.UNREGISTERED_MODULE,
                ScopeImportResult(mapOf("app-api" to normal, "domain-order" to normal)) to ScopeProblemCode.DUPLICATE_TYPE,
                ScopeImportResult(mapOf("app-api" to normal), listOf(ScopeProblem(ScopeProblemCode.MISSING_MODULE, "domain-order"))) to
                    ScopeProblemCode.MISSING_MODULE,
            )
        for ((scope, code) in cases) {
            val r = inspect(scope)
            assertFalse(r.evaluated)
            assertTrue(r.problems.any { it.code == code })
            assertTrue(r.rules.isEmpty())
        }
    }

    @Test fun `없는 위치나 잘못된 매핑 정책은 부분 성공으로 보고하지 않는다`() {
        val s = namingScope("app-api" to listOf(SubmitOrderUseCase::class.java))
        for (p in listOf(
            policy.copy(folders = policy.folders.filter { it.id != "order-application" }),
            policy.copy(folders = policy.folders.filter { it.id != "trading-application" }),
            policy.copy(naming = policy.naming.copy(storeTargets = mapOf("missing" to "unknown"))),
        )) {
            val r = inspect(s, p)
            assertFalse(r.evaluated)
            assertTrue(r.problems.isNotEmpty())
            assertEquals(emptyList(), r.violations)
        }
    }

    @Test fun `삭제 손상 실제 읽기 누락은 기존 수집 오류를 유지한다`() {
        val output = fixtureOutput(root.resolve("classes"), SubmitOrderUseCase::class.java, NewHelper::class.java)
        val expectations = ScopeExpectations(mapOf("app-api" to setOf(SubmitOrderUseCase::class.java.name)))
        val helper = output.resolve(NewHelper::class.java.name.replace('.', '/') + ".class")
        val missingRead =
            ProductionScopeImporter(BytecodeReader { ClassFileImporter().importClasses(SubmitOrderUseCase::class.java) })
                .load(listOf(ModuleOutput("app-api", listOf(output))), expectations)
        assertTrue(missingRead.problems.any { it.code == ScopeProblemCode.INCOMPLETE_IMPORT })
        assertFalse(inspect(missingRead).evaluated)
        Files.write(helper, byteArrayOf(1, 2, 3))
        val damaged = ProductionScopeImporter().load(listOf(ModuleOutput("app-api", listOf(output))), expectations)
        assertTrue(damaged.problems.any { it.code == ScopeProblemCode.READ_FAILURE })
        assertFalse(inspect(damaged).evaluated)
        Files.delete(output.resolve(SubmitOrderUseCase::class.java.name.replace('.', '/') + ".class"))
        assertFalse(inspect(ProductionScopeImporter().load(listOf(ModuleOutput("app-api", listOf(output))), expectations)).evaluated)
    }

    @Test fun `프로젝트 정책은 허용 폴더와 저장 포트의 구현 위치를 명시한다`() {
        val p = ProjectLayoutPolicy.target
        assertEquals(emptyList(), LayoutPolicyValidation.inspect(p, ProductionScope.requiredTypes.keys))
        assertEquals(emptyList(), PortPlacementPolicy.validate(p))
        assertEquals(139, p.folders.size)
        assertEquals("com.exchange.core.marketdata.book", p.folders.single { it.id == "market-data-book" }.packageName)
        assertEquals("com.exchange.core.marketdata.candle", p.folders.single { it.id == "market-data-candle" }.packageName)
        assertEquals("com.exchange.core.market", p.folders.single { it.id == "domain-market" }.packageName)
        assertEquals("com.exchange.core.order.market", p.folders.single { it.id == "order-market" }.packageName)
        assertEquals("com.exchange.core.order.reservation", p.folders.single { it.id == "order-reservation" }.packageName)
        assertEquals("com.exchange.core.settlement", p.folders.single { it.id == "domain-settlement" }.packageName)
        assertEquals("com.exchange.core.order.settlement", p.folders.single { it.id == "order-settlement" }.packageName)
        val matchingFolders = p.folders.filter { it.module == "domain-matching" }.associate { it.id to it.packageName }
        assertEquals(
            mapOf(
                "matching-command" to "com.exchange.core.matching.command",
                "matching-event" to "com.exchange.core.matching.event",
                "matching-book" to "com.exchange.core.matching.book",
                "matching-result" to "com.exchange.core.matching.result",
                "matching-engine" to "com.exchange.core.matching.engine",
                "matching-processor" to "com.exchange.core.matching.processor",
            ),
            matchingFolders,
        )
        val ledgerFolders = p.folders.filter { it.module == "domain-ledger" }.associate { it.id to it.packageName }
        assertEquals(
            mapOf(
                "ledger-balance" to "com.exchange.core.ledger.balance",
                "ledger-transaction" to "com.exchange.core.ledger.transaction",
                "ledger-account" to "com.exchange.core.ledger.account",
                "ledger-opening" to "com.exchange.core.ledger.opening",
                "ledger-reconciliation" to "com.exchange.core.ledger.reconciliation",
            ),
            ledgerFolders,
        )
        assertEquals("com.exchange.core.api.ledger.application.port", p.folders.single { it.id == "ledger-ports" }.packageName)
        assertEquals("ledger-persistence", p.naming.storeTargets["ledger-ports"])
        assertFalse(ledgerFolders.keys.any { it in p.naming.storeTargets })
        val tradingFolders =
            p.folders
                .filter { it.module == "domain-trading" }
                .map { it.packageName }
                .toSet()
        assertEquals(
            setOf(
                "request",
                "request.inbox",
                "request.topology",
                "request.execution",
                "encoding",
                "admission",
                "settlement",
                "matching",
                "runtime",
                "protocol",
                "protocol.capacity",
                "protocol.dispatch",
                "protocol.result",
                "funding",
                "funding.state",
                "funding.dispatch",
                "funding.ledger",
                "funding.recovery",
                "policy",
                "history",
                "history.query",
                "history.checkpoint",
            ).map { "com.exchange.core.trading.$it" }.toSet(),
            tradingFolders,
        )
        assertEquals("com.exchange.core.trading.history", p.folders.single { it.id == "domain-trading-history" }.packageName)
        assertEquals("com.exchange.core.api.ledger.application", p.folders.single { it.id == "ledger-application" }.packageName)
        assertEquals("com.exchange.core.api.order.application.port", p.folders.single { it.id == "order-ports" }.packageName)
        assertEquals("order-persistence", p.naming.storeTargets["order-ports"])
        assertFalse("domain-order" in p.naming.storeTargets)
        assertEquals("com.exchange.core.api.market.api", p.folders.single { it.id == "market-http" }.packageName)
        assertEquals("com.exchange.core.api.market.application", p.folders.single { it.id == "market-application" }.packageName)
        assertEquals("com.exchange.core.api.trading.api", p.folders.single { it.id == "trading-http" }.packageName)
        assertEquals("com.exchange.core.api.trading.application", p.folders.single { it.id == "trading-application" }.packageName)
        assertEquals("com.exchange.core.api.market.application.port", p.folders.single { it.id == "market-ports" }.packageName)
        assertEquals(
            "com.exchange.core.api.market.infrastructure.persistence",
            p.folders.single { it.id == "market-persistence" }.packageName,
        )
        assertEquals("market-persistence", p.naming.storeTargets["market-ports"])
        assertEquals("com.exchange.core.api.ledger.stream.infrastructure.kafka", p.folders.single { it.id == "trading-kafka" }.packageName)
        assertEquals("com.exchange.core.api.marketdata.infrastructure.redis", p.folders.single { it.id == "trading-redis" }.packageName)
        assertEquals("com.exchange.core.api.marketdata.application.port", p.folders.single { it.id == "marketdata-ports" }.packageName)
        val marketDataQuery = p.folders.single { it.id == "marketdata-query" }
        assertEquals("app-market-data", marketDataQuery.module)
        assertEquals("com.exchange.core.api.marketdata.infrastructure.query", marketDataQuery.packageName)
        assertEquals("trading-persistence", p.naming.storeTargets["trading-ports"])
        assertEquals("trading-persistence", p.naming.storeTargets["ledger-stream-ports"])
        assertEquals("app-market-data", p.folders.single { it.id == "trading-redis" }.module)
        assertEquals("app-ledger-stream", p.folders.single { it.id == "trading-kafka" }.module)
        assertEquals("app-trading-projection", p.folders.single { it.id == "trading-persistence" }.module)
        assertEquals("trading-history", p.naming.storeTargets["domain-trading-history"])
        assertEquals("com.exchange.core.api.trading.infrastructure.history", p.folders.single { it.id == "trading-history" }.packageName)
        assertEquals("com.exchange.core.api.trading.infrastructure.recovery", p.folders.single { it.id == "trading-recovery" }.packageName)
        assertEquals("com.exchange.core.api.matching.application.port", p.folders.single { it.id == "matching-ports" }.packageName)
        assertEquals("com.exchange.core.api.trading.infrastructure.aeron", p.folders.single { it.id == "development-aeron" }.packageName)
        val generatedRoot = "build/generated/sources/proto/main/java"
        assertEquals(
            listOf(AllowedSourceRoot("app-trading-protocol", generatedRoot, ":app-trading-protocol:generateProto")),
            p.roots.filter { it.producer != null },
        )
        val generatedFolder = p.folders.single { it.id == "admission-generated-codec" }
        assertEquals("app-trading-protocol", generatedFolder.module)
        assertEquals("app-trading-protocol", p.folders.single { it.id == "admission-codec" }.module)
        assertEquals("app-trading-history", p.folders.single { it.id == "trading-history" }.module)
        assertEquals(generatedRoot, generatedFolder.sourceRoot)
        assertEquals("com/exchange/core/api/trading/infrastructure/codec/generated", generatedFolder.folder)
        assertEquals("com.exchange.core.api.trading.infrastructure.codec", p.folders.single { it.id == "admission-codec" }.packageName)
        assertTrue(p.folders.all { it.reason.isNotBlank() })
        assertTrue(p.folders.none { it.folder.endsWith("/internal") })
    }

    @Test fun `필요한 간접 상위 정의가 없으면 단서 없는 이름도 거짓 통과하지 않는다`() {
        val parent = root.resolve("com/example/UnreadableParent.java")
        val worker = root.resolve("com/example/OrderWorker.java")
        Files.createDirectories(parent.parent)
        Files.writeString(parent, "package com.example; public class UnreadableParent {}")
        Files.writeString(worker, "package com.example; public class OrderWorker extends UnreadableParent {}")
        val output = root.resolve("classes")
        Files.createDirectories(output)
        assertEquals(
            0,
            ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", output.toString(), parent.toString(), worker.toString()),
        )
        Files.delete(output.resolve("com/example/UnreadableParent.class"))
        val scope = ScopeImportResult(mapOf("app-api" to ClassFileImporter().importPath(output)))
        val r = inspect(scope)
        assertFalse(r.evaluated)
        assertTrue(r.problems.any { it.detail?.contains("UnreadableParent") == true })
        assertTrue(r.rules.isEmpty())
    }

    @Test fun `named nested와 companion은 자신의 이름 단서로 검사한다`() {
        val t = NamedContainer.RefreshUseCase::class.java
        val r = namingInspect(policy, t)
        r.assertReady()
        assertEquals(emptyList(), r.violations)
        assertEquals(setOf(t.name), r.selected("UseCase"))
    }

    @Test fun `JvmMultifile의 kind만으로 이름 검사를 제외하고 원본 그래프를 만들지 않는다`() {
        val names = listOf("NamingOperations", "NamingOperations__MultiOneKt", "NamingOperations__MultiTwoKt")
        val carriers = names.map { Class.forName("$namingPkg.$it", false, javaClass.classLoader) }
        val r = namingInspect(policy, *carriers.toTypedArray())
        r.assertReady()
        assertTrue(r.evaluatedTypes.isEmpty())
        assertEquals(emptyList(), r.violations)
    }
}
