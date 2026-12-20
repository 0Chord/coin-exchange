package com.exchange.architecture

import com.exchange.architecture.support.ProductionScope
import com.exchange.architecture.support.ProductionScopeImporter
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import kotlin.test.Test
import kotlin.test.assertTrue

class KafkaPublicationBoundaryTest {
    @Test fun `운영 코드에서는 Kafka 어댑터만 클라이언트를 사용하고 설정만 어댑터를 조립한다`() {
        val scope =
            ProductionScopeImporter().load(
                ProductionScope.outputs(),
                ProductionScope.expectations(),
                ProductionScope.nonProductionTargets(),
            )
        assertTrue(scope.problems.isEmpty(), scope.problems.toString())
        val adapter = "com.exchange.core.api.ledger.stream.infrastructure.kafka.."
        val config = "com.exchange.core.api.config.."
        val clientBoundary =
            noClasses()
                .that()
                .resideOutsideOfPackage(adapter)
                .should()
                .dependOnClassesThat()
                .resideInAPackage("org.apache.kafka..")
        val adapterBoundary =
            noClasses()
                .that()
                .resideOutsideOfPackages(adapter, config)
                .should()
                .dependOnClassesThat()
                .resideInAPackage(adapter)
        for (classes in scope.classesByModule.values) {
            clientBoundary.check(classes)
            adapterBoundary.check(classes)
        }
    }
}
