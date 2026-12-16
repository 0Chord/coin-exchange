package com.exchange.core.api.config

import org.springframework.core.env.Environment
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

internal fun readOrderQueryNodeProperties(environment: Environment): List<Map<String, String>> {
    val configFiles =
        environment.getRequiredProperty("exchange.order-query.archive-node-configs").split(',').map { Path.of(it.trim()).normalize() }
    require(configFiles.size in 1..9 && configFiles.distinct().size == configFiles.size && configFiles.all(Path::isAbsolute))
    return configFiles.map { file ->
        val values = Properties()
        Files.newInputStream(file).use(values::load)
        values.stringPropertyNames().associateWith(values::getProperty)
    }
}
