package com.exchange.architecture

import com.exchange.architecture.fixtures.packagedirection.delivery.Delivery
import com.exchange.architecture.fixtures.packagedirection.ledger.application.ReadLedger
import com.exchange.architecture.fixtures.packagedirection.ledger.application.ReadLedgerImpl
import com.exchange.architecture.fixtures.packagedirection.ledger.application.model.Entry
import com.exchange.architecture.fixtures.packagedirection.ledger.application.port.Journal
import com.exchange.architecture.fixtures.packagedirection.ledger.infrastructure.SqlJournal
import com.exchange.architecture.fixtures.packagedirection.orders.OrderReader
import com.exchange.architecture.fixtures.packagedirection.request.Request
import com.exchange.architecture.fixtures.packagedirection.service.Service
import com.exchange.architecture.rules.ApplicationPackageDirection
import com.tngtech.archunit.core.importer.ClassFileImporter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApplicationPackageDirectionTest {
    @Test
    fun `세 패키지에 걸친 순환은 각 경로의 실제 참조를 남긴다`() {
        val classes = ClassFileImporter().importClasses(Request::class.java, Service::class.java, Delivery::class.java)
        val cycle = ApplicationPackageDirection.cycles(classes).single()
        assertEquals(3, cycle.size)
        for (type in listOf(Request::class.java, Service::class.java, Delivery::class.java)) {
            assertTrue(cycle.any { type.name in it }, cycle.toString())
        }
    }

    @Test
    fun `수집 대상 밖으로 나가는 의존성은 앱 내부 순환으로 보지 않는다`() {
        val classes = ClassFileImporter().importClasses(Request::class.java, Service::class.java)
        assertTrue(ApplicationPackageDirection.cycles(classes).isEmpty())
    }

    @Test
    fun `다른 업무 모듈의 진입 인터페이스와 모델과 포트만 사용하고 조립은 앱에서 한다`() {
        val query = ClassFileImporter().importClass(OrderReader::class.java)
        val ledger =
            ClassFileImporter().importClasses(
                ReadLedger::class.java,
                ReadLedgerImpl::class.java,
                Entry::class.java,
                Journal::class.java,
                SqlJournal::class.java,
            )

        fun references(module: String) =
            ApplicationPackageDirection.outsideContracts(mapOf(module to listOf(query), "app-ledger" to ledger))

        val violations = references("app-order")
        assertEquals(setOf(ReadLedgerImpl::class.java.name, SqlJournal::class.java.name), violations.map { it.targetClass.name }.toSet())
        assertTrue(references("app-api").isEmpty())
        assertTrue(ApplicationPackageDirection.outsideContracts(mapOf("app-ledger" to (ledger + query))).isEmpty())
    }
}
