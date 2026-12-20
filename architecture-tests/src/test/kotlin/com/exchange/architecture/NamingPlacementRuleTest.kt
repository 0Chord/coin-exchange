package com.exchange.architecture

import com.exchange.architecture.fixtures.naming.AbstractUseCase
import com.exchange.architecture.fixtures.naming.AmendOrderRequest
import com.exchange.architecture.fixtures.naming.ApiErrorResponse
import com.exchange.architecture.fixtures.naming.ApiExceptionHandler
import com.exchange.architecture.fixtures.naming.BalancePolicy
import com.exchange.architecture.fixtures.naming.BootEntry
import com.exchange.architecture.fixtures.naming.CancelOrderUseCase
import com.exchange.architecture.fixtures.naming.Config
import com.exchange.architecture.fixtures.naming.CoreAmount
import com.exchange.architecture.fixtures.naming.CoreEvent
import com.exchange.architecture.fixtures.naming.DataUseCase
import com.exchange.architecture.fixtures.naming.EntityRow
import com.exchange.architecture.fixtures.naming.EnumResolver
import com.exchange.architecture.fixtures.naming.EnumUseCase
import com.exchange.architecture.fixtures.naming.ErrorResponse
import com.exchange.architecture.fixtures.naming.ExplicitOrderConfig
import com.exchange.architecture.fixtures.naming.FakeRequest
import com.exchange.architecture.fixtures.naming.FeeTierResolver
import com.exchange.architecture.fixtures.naming.JournalEntity
import com.exchange.architecture.fixtures.naming.MatchingCoordinator
import com.exchange.architecture.fixtures.naming.OrderConfig
import com.exchange.architecture.fixtures.naming.OrderResponse
import com.exchange.architecture.fixtures.naming.OrderState
import com.exchange.architecture.fixtures.naming.OrderSubmissionService
import com.exchange.architecture.fixtures.naming.QueryWalletUseCase
import com.exchange.architecture.fixtures.naming.QueryWalletUseCaseImpl
import com.exchange.architecture.fixtures.naming.Request
import com.exchange.architecture.fixtures.naming.ReserveOrderUseCase
import com.exchange.architecture.fixtures.naming.RuleCalculator
import com.exchange.architecture.fixtures.naming.SubmitOrderUseCase
import com.exchange.architecture.fixtures.naming.SweepUseCase
import com.exchange.architecture.fixtures.naming.TestApplication
import com.exchange.architecture.fixtures.naming.TradingFeeCalculator
import com.exchange.architecture.fixtures.naming.UseCase
import com.exchange.architecture.fixtures.naming.Wiring
import com.exchange.architecture.fixtures.naming.WrongAdvice
import com.exchange.architecture.fixtures.naming.WrongService
import com.exchange.architecture.fixtures.naming.WrongUseCase
import com.exchange.architecture.fixtures.naming.WrongUseCaseImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NamingPlacementRuleTest {
    @Test fun `UseCase Service Coordinator는 구체 선언과 각각의 위치를 검사한다`() {
        val p = namingPolicy("order-application" to namingPkg)
        val r =
            namingInspect(
                p,
                CancelOrderUseCase::class.java,
                WrongService::class.java,
                DataUseCase::class.java,
                SweepUseCase::class.java,
                WrongUseCase::class.java,
                AbstractUseCase::class.java,
                EnumUseCase::class.java,
                UseCase::class.java,
            )
        r.assertReady()
        for (t in listOf(
            CancelOrderUseCase::class.java,
            WrongService::class.java,
            DataUseCase::class.java,
            SweepUseCase::class.java,
        )) {
            assertEquals(emptySet(), r.items(t))
        }
        for (t in listOf(
            WrongUseCase::class.java,
            AbstractUseCase::class.java,
            EnumUseCase::class.java,
        )) {
            assertEquals(setOf("declaration"), r.items(t))
        }
        assertEquals(setOf("name"), r.items(UseCase::class.java))
        val normal = namingInspect(namingPolicy("matching-application" to namingPkg), MatchingCoordinator::class.java)
        normal.assertReady()
        assertEquals(emptyList(), normal.violations)
        assertEquals(setOf("module", "package"), namingInspect(p, MatchingCoordinator::class.java).items(MatchingCoordinator::class.java))
    }

    @Test fun `UseCase와 Service의 업무상 정확한 이름은 형식 검사로 결정하지 않는다`() {
        val r =
            namingInspect(
                namingPolicy("order-application" to namingPkg),
                OrderSubmissionService::class.java,
                ReserveOrderUseCase::class.java,
            )
        r.assertReady()
        assertEquals(emptyList(), r.violations)
    }

    @Test fun `코어 모듈의 UseCase는 허용하지 않는다`() {
        for ((module, folder) in listOf("domain-order" to "domain-order", "domain-ledger" to "ledger-balance")) {
            val r = namingInspect(namingPolicy(folder to namingPkg), CancelOrderUseCase::class.java, module = module)
            r.assertReady()
            assertTrue("module" in r.items(CancelOrderUseCase::class.java))
        }
    }

    @Test fun `UseCase 인터페이스에는 같은 패키지에서 실제 구현한 구체 타입이 필요하다`() {
        val policy = namingPolicy("order-application" to namingPkg)
        val accepted = namingInspect(policy, QueryWalletUseCase::class.java, QueryWalletUseCaseImpl::class.java)
        accepted.assertReady()
        assertEquals(emptyList(), accepted.violations)
        assertEquals(setOf(QueryWalletUseCase::class.java.name), accepted.selected("UseCase"))
        assertEquals(
            setOf("declaration"),
            namingInspect(policy, WrongUseCase::class.java, WrongUseCaseImpl::class.java).items(WrongUseCase::class.java),
        )
    }

    @Test fun `Calculator와 Resolver는 fee order의 일반 클래스나 인터페이스다`() {
        for (module in listOf("domain-fee", "domain-order")) {
            val p = namingPolicy(module to namingPkg)
            val r =
                namingInspect(p, TradingFeeCalculator::class.java, FeeTierResolver::class.java, RuleCalculator::class.java, module = module)
            r.assertReady()
            assertEquals(emptyList(), r.violations)
        }
        val r =
            namingInspect(
                namingPolicy("ledger-balance" to namingPkg),
                TradingFeeCalculator::class.java,
                EnumResolver::class.java,
                module = "domain-ledger",
            )
        r.assertReady()
        assertTrue("module" in r.items(TradingFeeCalculator::class.java))
        assertTrue("declaration" in r.items(EnumResolver::class.java))
    }

    @Test fun `trading에는 Calculator만 허용하고 Resolver 위치는 확장하지 않는다`() {
        // 패키지를 같게 두어 Resolver의 추가 허용 여부를 실제 모듈 소속으로만 확인한다.
        val result =
            namingInspect(
                namingPolicy("domain-trading-admission" to namingPkg, "domain-order" to namingPkg),
                TradingFeeCalculator::class.java,
                RuleCalculator::class.java,
                FeeTierResolver::class.java,
                module = "domain-trading",
            )

        result.assertReady()
        assertEquals(emptySet(), result.items(TradingFeeCalculator::class.java))
        assertEquals(emptySet(), result.items(RuleCalculator::class.java))
        assertEquals(setOf("module"), result.items(FeeTierResolver::class.java))
        assertEquals(setOf(FeeTierResolver::class.java.name), result.violations.map { it.subject }.toSet())
    }

    @Test fun `trading Calculator 허용이 app의 계산기 위치까지 열지 않는다`() {
        val result =
            namingInspect(
                namingPolicy("order-application" to namingPkg, "domain-trading-admission" to namingPkg),
                TradingFeeCalculator::class.java,
            )

        result.assertReady()
        assertEquals(setOf("module"), result.items(TradingFeeCalculator::class.java))
    }

    @Test fun `Config는 이름 어노테이션 위치 세 조건을 각각 잡는다`() {
        val p = namingPolicy("config" to namingPkg)
        val r = namingInspect(p, ExplicitOrderConfig::class.java, Wiring::class.java, OrderConfig::class.java, Config::class.java)
        r.assertReady()
        assertEquals(emptySet(), r.items(ExplicitOrderConfig::class.java))
        assertEquals(setOf("name"), r.items(Wiring::class.java))
        assertEquals(setOf("declaration"), r.items(OrderConfig::class.java))
        assertEquals(setOf("name"), r.items(Config::class.java))
        assertEquals(
            setOf("package"),
            namingInspect(namingPolicy(), ExplicitOrderConfig::class.java).items(ExplicitOrderConfig::class.java),
        )
    }

    @Test fun `Boot의 표준 Configuration 의미만으로 Config 규칙에 선택하지 않는다`() {
        val r = namingInspect(namingPolicy("bootstrap" to namingPkg), TestApplication::class.java)
        r.assertReady()
        assertEquals(emptyList(), r.violations)
        assertEquals(setOf(TestApplication::class.java.name), r.selected("bootstrap"))
        assertTrue(r.selected("config").isEmpty())
        val wrong = namingInspect(namingPolicy(), TestApplication::class.java)
        assertEquals(setOf("package"), wrong.items(TestApplication::class.java))
        assertEquals(
            setOf("name"),
            namingInspect(namingPolicy("bootstrap" to namingPkg), BootEntry::class.java).items(BootEntry::class.java),
        )
    }

    @Test fun `Advice와 Entity는 직접 표준 어노테이션이 있을 때 이름과 위치를 검사한다`() {
        for ((area, good, bad) in listOf(
            Triple("http-errors", ApiExceptionHandler::class.java, WrongAdvice::class.java),
            Triple("matching-persistence", JournalEntity::class.java, EntityRow::class.java),
        )) {
            val r = namingInspect(namingPolicy(area to namingPkg), good, bad)
            r.assertReady()
            assertEquals(emptySet(), r.items(good))
            assertEquals(setOf("name"), r.items(bad))
            val missingLocation = if (area == "http-errors") setOf("package") else setOf("package", "module")
            assertEquals(missingLocation, namingInspect(namingPolicy(), good).items(good))
        }
    }

    @Test fun `Request Response ErrorResponse는 접미사와 자기 위치만 검사한다`() {
        val http =
            namingInspect(
                namingPolicy("order-http" to namingPkg),
                AmendOrderRequest::class.java,
                FakeRequest::class.java,
                Request::class.java,
                OrderResponse::class.java,
            )
        http.assertReady()
        assertEquals(setOf(Request::class.java.name), http.violations.map { it.subject }.toSet())
        assertEquals(setOf("name"), http.items(Request::class.java))
        val error = namingInspect(namingPolicy("http-errors" to namingPkg), ApiErrorResponse::class.java, ErrorResponse::class.java)
        error.assertReady()
        assertEquals(setOf("name"), error.items(ErrorResponse::class.java))
        assertTrue(error.selected("http-data").isEmpty())
        assertEquals(setOf("package"), namingInspect(namingPolicy(), AmendOrderRequest::class.java).items(AmendOrderRequest::class.java))
    }

    @Test fun `코어 일반 이름과 중첩 데이터는 공통 역할 추론을 하지 않는다`() {
        val r =
            namingInspect(
                namingPolicy("domain-order" to namingPkg),
                BalancePolicy::class.java,
                CoreEvent::class.java,
                CoreAmount::class.java,
                SubmitOrderUseCase.Result::class.java,
                OrderState::class.java,
                module = "domain-order",
            )
        r.assertReady()
        assertEquals(emptyList(), r.violations)
        assertTrue(r.rules.all { it.targets.isEmpty() })
    }
}
