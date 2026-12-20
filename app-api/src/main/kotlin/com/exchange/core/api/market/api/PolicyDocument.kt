package com.exchange.core.api.market.api

import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyTemplate
import jakarta.servlet.http.HttpServletRequest
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.type.LogicalType
import tools.jackson.module.kotlin.KotlinModule

internal object PolicyDocument {
    private const val MAX_JSON = 1024 * 1024
    private val mapper =
        JsonMapper
            .builder()
            .addModule(KotlinModule.Builder().build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(
                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
            ).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual) { config ->
                listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)
                    .forEach { config.setCoercion(it, CoercionAction.Fail) }
            }.build()

    fun <T> read(
        request: HttpServletRequest,
        type: Class<T>,
    ): T {
        val bytes = request.inputStream.readNBytes(MAX_JSON + 1)
        require(bytes.size in 1..MAX_JSON)
        val json = requireNotNull(mapper.readTree(bytes))
        require(json.isObject)
        if (type == PolicyDraft::class.java) {
            json.path("members").forEach { require(it.has("tierId")) }
            atoms(json.path("release"), reading = true)
        }
        return mapper.treeToValue(json, type)
    }

    fun write(value: Any): JsonNode {
        val body = mapper.valueToTree<JsonNode>(value)
        val json = if (value is PolicyTemplate) body.path("release") else body
        atoms(if (json.has("draft")) json.path("draft").path("release") else json, reading = false)
        return json
    }

    private fun atoms(
        release: JsonNode,
        reading: Boolean,
    ) {
        fun JsonNode.convert(name: String) {
            require(this is ObjectNode && has(name))
            val value = path(name)
            if (value.isNull) return
            if (reading) {
                require(value.isString && value.asString().matches(Regex("[1-9][0-9]{0,18}")))
                put(name, value.asString().toLong())
            } else {
                put(name, value.asString())
            }
        }
        for (market in release.path("markets")) {
            require(market is ObjectNode)
            if (reading && !market.has("marketRevision")) market.put("marketRevision", 0L)
            market.convert("executionStep")
            market.convert("entryStep")
            market.path("bands").forEach {
                it.convert("fromInclusive")
                it.convert("tick")
            }
            market.path("limits").forEach {
                it.convert("minimumAmount")
                it.convert("maximumAmount")
            }
        }
    }
}
