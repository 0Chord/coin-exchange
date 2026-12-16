package com.exchange.architecture.rules

import com.tngtech.archunit.core.domain.Dependency
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.library.cycle_detection.CycleDetector
import com.tngtech.archunit.library.cycle_detection.Edge

internal object ApplicationPackageDirection {
    fun cycles(classes: Iterable<JavaClass>): List<List<String>> {
        val packages = classes.associate { it.name to it.packageName }
        val references = linkedMapOf<Pair<String, String>, String>()
        for (source in classes) {
            for (dependency in source.directDependenciesFromSelf) {
                val target = packages[dependency.targetClass.baseComponentType.name] ?: continue
                if (target == source.packageName) continue
                references.putIfAbsent(source.packageName to target, dependency.description)
            }
        }

        val edges = references.keys.map { (from, to) -> Edge.create(from, to) }
        return CycleDetector.detectCycles(packages.values.toSet(), edges).map { cycle ->
            cycle.edges.map { references.getValue(it.origin to it.target) }
        }
    }

    fun outsideContracts(applications: Map<String, Iterable<JavaClass>>): List<Dependency> {
        val owners = applications.flatMap { (module, types) -> types.map { it.name to module } }.toMap()
        val businessModules = applications.filterValues { types -> types.any { ".application." in it.name } }.keys
        return applications.filterKeys { it != "app-api" }.flatMap { (module, types) ->
            types.flatMap { origin ->
                origin.directDependenciesFromSelf.filter { dependency ->
                    val target = dependency.targetClass.baseComponentType
                    val owner = owners[target.name]
                    owner != module && owner in businessModules && !isContract(target)
                }
            }
        }
    }

    private fun isContract(type: JavaClass): Boolean {
        val path = type.packageName
        if (path.endsWith(".application")) return type.isInterface
        val section = path.substringAfter(".application.", "").substringBefore('.')
        return section == "model" || section == "port"
    }
}
