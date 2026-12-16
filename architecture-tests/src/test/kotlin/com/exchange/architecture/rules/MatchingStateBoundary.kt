package com.exchange.architecture.rules

import com.exchange.architecture.support.ScopeImportResult
import com.exchange.architecture.support.ScopeProblem
import com.exchange.architecture.support.ScopeProblemCode

data class MatchingStateBoundaryResult(
    val problems: List<ScopeProblem>,
    val violations: List<ArchitectureViolation>,
    val checkedTypes: Set<String>,
) {
    val evaluated: Boolean get() = problems.isEmpty()
}

/** 운영 앱 모듈의 매칭 상태 직접 참조만 검사한다. 내부 변경·콜백 실행은 동작 테스트의 범위다. */
object MatchingStateBoundary {
    private val coreTypes =
        setOf(
            "com.exchange.core.matching.engine.MatchingEngine",
            "com.exchange.core.matching.engine.MarketState",
            "com.exchange.core.matching.book.BookOrder",
            "com.exchange.core.matching.book.PriceLevel",
            "com.exchange.core.matching.book.OrderBook",
        )
    private const val PROCESSOR_CONTRACT = "com.exchange.core.matching.processor.MarketCommandProcessor"
    private const val PROCESSOR_IMPLEMENTATION = "com.exchange.core.matching.processor.InMemoryMarketCommandProcessor"

    fun inspect(scope: ScopeImportResult): MatchingStateBoundaryResult {
        val problems = scope.problems.toMutableList()
        for (module in listOf("app-api", "domain-matching")) {
            val classes = scope.classesByModule[module]
            if (classes == null) {
                problems += ScopeProblem(ScopeProblemCode.MISSING_MODULE, module)
            } else if (classes.none()) {
                problems += ScopeProblem(ScopeProblemCode.EMPTY_MODULE, module)
            }
        }
        val definitions =
            scope.classesByModule["domain-matching"]
                ?.map { it.name }
                .orEmpty()
                .toSet()
        for (name in coreTypes + PROCESSOR_IMPLEMENTATION + PROCESSOR_CONTRACT) {
            if (name !in definitions) problems += ScopeProblem(ScopeProblemCode.MISSING_REQUIRED_TYPE, name)
        }
        if (problems.isNotEmpty()) return MatchingStateBoundaryResult(problems.distinct(), emptyList(), emptySet())

        val sources =
            scope.classesByModule
                .filterKeys { it.startsWith("app-") }
                .values
                .flatten()
        val violations =
            sources
                .flatMap { origin ->
                    val configuration =
                        origin.packageName == "com.exchange.core.api.config" &&
                            origin.isAnnotatedWith("org.springframework.context.annotation.Configuration")
                    origin.directDependenciesFromSelf.mapNotNull { dependency ->
                        val target = dependency.targetClass.baseComponentType.name
                        val forbidden = target in coreTypes || (target == PROCESSOR_IMPLEMENTATION && !configuration)
                        if (!forbidden) {
                            null
                        } else {
                            ArchitectureViolation(
                                "ARCH-07",
                                origin.name,
                                target,
                                "운영 매칭 상태 직접 참조 금지 | ${dependency.description}",
                                origin.source.flatMap { it.fileName }.orElse(null),
                                dependency.sourceCodeLocation.lineNumber.takeIf { it > 0 },
                                "engineering/state-access-boundaries-spec.md",
                            )
                        }
                    }
                }.distinct()
                .sortedWith(compareBy({ it.originType }, { it.targetType }, { it.lineNumber }, { it.description }))
        return MatchingStateBoundaryResult(emptyList(), violations, sources.map { it.name }.toSortedSet())
    }
}
