package com.exchange.architecture.rules

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.library.dependencies.SliceAssignment
import com.tngtech.archunit.library.dependencies.SliceIdentifier
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices
import kotlin.test.assertTrue

private const val ROOT = "com.exchange.core.trading"

internal object TradingDependencies {
    fun check(trading: JavaClasses) {
        slices()
            .matching("$ROOT.(*)..")
            .should()
            .beFreeOfCycles()
            .check(trading)
        slices()
            .matching("$ROOT.(**)")
            .should()
            .beFreeOfCycles()
            .check(trading)
        slices()
            .assignedFrom(TradingSourceFiles)
            .should()
            .beFreeOfCycles()
            .check(trading)
        checkEngineIsolation(trading)
    }

    private fun checkEngineIsolation(trading: JavaClasses) {
        for (origin in trading) {
            val opposite =
                when (origin.area()) {
                    "funding" -> "matching"
                    "matching" -> "funding"
                    else -> continue
                }
            val crossings = origin.directDependenciesFromSelf.filter { it.targetClass.area() == opposite }
            assertTrue(crossings.isEmpty(), "자금과 매칭은 공용 계약을 통해서만 연결합니다. $crossings")
        }
    }

    private fun JavaClass.area(): String {
        val name = baseComponentType.packageName
        if (!name.startsWith("$ROOT.")) return ""
        return name.removePrefix("$ROOT.").substringBefore('.')
    }
}

private object TradingSourceFiles : SliceAssignment {
    override fun getDescription(): String = "domain-trading Kotlin source files"

    override fun getIdentifierOf(javaClass: JavaClass): SliceIdentifier {
        val type = javaClass.baseComponentType
        if (!type.packageName.startsWith("$ROOT.")) return SliceIdentifier.ignore()
        val fileName = type.source.flatMap { it.fileName }.orElseGet { type.name.substringBefore('$') }
        return SliceIdentifier.of(type.packageName, fileName)
    }
}
