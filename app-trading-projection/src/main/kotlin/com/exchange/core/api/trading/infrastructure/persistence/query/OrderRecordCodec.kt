package com.exchange.core.api.trading.infrastructure.persistence.query

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.model.OrderQueryProgress
import com.exchange.core.api.trading.application.model.order.OrderQueryBatch
import com.exchange.core.api.trading.application.model.order.OrderQueryNamespace
import com.exchange.core.api.trading.application.model.order.OrderQueryRecord
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.type.LogicalType
import tools.jackson.module.kotlin.KotlinModule
import java.sql.ResultSet

internal class OrderRecordCodec(
    private val namespace: OrderQueryNamespace,
    private val namespaceKey: String,
) {
    private val mapper =
        JsonMapper
            .builder()
            .addModule(KotlinModule.Builder().build())
            .enable(
                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
            ).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual) { config ->
                listOf(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)
                    .forEach { config.setCoercion(it, CoercionAction.Fail) }
            }.build()

    val marketsPayload = mapper.writeValueAsString(namespace.markets.sorted())

    fun parseMarkets(json: String): Set<String> {
        val markets = mapper.readTree(json)
        require(markets.isArray && markets.size() > 0)
        val marketIds =
            (0 until markets.size()).map { index ->
                val market = markets.path(index)
                require(market.isString)
                market.asString()
            }
        require(marketIds == marketIds.distinct().sorted()) { "stored market list is not canonical" }
        return marketIds.toSet()
    }

    fun progress(rows: ResultSet): OrderQueryProgress =
        stored {
            require(rows.getString("namespace") == namespaceKey)
            require(mapper.readTree(rows.getString("supported_markets")) == mapper.readTree(marketsPayload))
            OrderQueryProgress(
                OrderQueryLifecycle.valueOf(rows.getString("lifecycle")),
                rows.getLong("applied_revision"),
                rows.getLong("observed_revision"),
                rows.getLong("covered_admission_sequence"),
                rows.getTimestamp("updated_at").toInstant(),
            )
        }

    fun record(rows: ResultSet): OrderQueryRecord =
        stored {
            val payload = mapper.readTree(rows.getString("record_payload"))
            val isExpiringOrder = payload.path("timeInForce").asString() == "GTD"
            val fields = if (isExpiringOrder) GTD_RECORD_FIELDS else RECORD_FIELDS
            require(payload.isObject && payload.propertyNames().toSet() == fields)
            if (isExpiringOrder) require(payload.path("expiresAtEpochMillis").isIntegralNumber)
            val stream = payload.path("resultStream")
            if (!stream.isNull) require(stream.isObject && stream.propertyNames().toSet() == STREAM_FIELDS)
            val record = mapper.treeToValue(payload, OrderQueryRecord::class.java)
            namespace.requireRecord(record)
            require(record.marketId == rows.getString("market_id"))
            require(record.orderId == rows.getString("order_id"))
            require(record.admissionSequence == rows.getLong("admission_sequence"))
            require(record.marketAdmissionSequence == rows.getLong("market_admission_sequence"))
            record
        }

    fun batchPayload(batch: OrderQueryBatch): String =
        mapper.writeValueAsString(
            mapOf(
                "expectedRevision" to batch.expectedRevision,
                "coveredAdmissionSequence" to batch.coveredAdmissionSequence,
                "records" to batch.records.sortedWith(compareBy({ it.marketId }, { it.orderId })).map(::recordPayload),
            ),
        )

    fun encode(record: OrderQueryRecord): String = mapper.writeValueAsString(recordPayload(record))

    /** 파생 필드를 제외한 생성자 인자만 저장한다. */
    private fun recordPayload(record: OrderQueryRecord): Map<String, Any?> {
        val payload =
            mapOf(
                "fundsLineage" to record.fundsLineage,
                "marketId" to record.marketId,
                "userId" to record.userId,
                "side" to record.side,
                "orderType" to record.orderType,
                "timeInForce" to record.timeInForce,
                "price" to record.price,
                "initialQuantity" to record.initialQuantity,
                "admissionSequence" to record.admissionSequence,
                "marketAdmissionSequence" to record.marketAdmissionSequence,
                "filledQuantity" to record.filledQuantity,
                "remainingQuantity" to record.remainingQuantity,
                "cancelledQuantity" to record.cancelledQuantity,
                "notExecutedQuantity" to record.notExecutedQuantity,
                "state" to record.state,
                "resultStream" to
                    record.resultStream?.let {
                        mapOf(
                            "matchingLineage" to it.matchingLineage,
                            "fundsLineage" to it.fundsLineage,
                            "marketId" to it.marketId.value,
                            "ownershipEpoch" to it.ownershipEpoch,
                            "configurationVersion" to it.configurationVersion,
                        )
                    },
                "lastAffectedResultSequence" to record.lastAffectedResultSequence,
                "financialThrough" to record.financialThrough,
                "quoteBudget" to record.quoteBudget,
                "executedQuoteAmount" to record.executedQuoteAmount,
                "actualFee" to record.actualFee,
                "unusedQuoteBudget" to record.unusedQuoteBudget,
                "terminationReason" to record.terminationReason?.name,
                "referencePrice" to record.referencePrice,
            )
        val expiry = record.expiresAtEpochMillis ?: return payload
        return payload + ("expiresAtEpochMillis" to expiry)
    }

    private fun <T> stored(action: () -> T): T =
        try {
            action()
        } catch (_: Exception) {
            inconsistent()
        }

    fun inconsistent(): Nothing = throw OrderQueryInconsistentException("stored order query state is inconsistent")

    private companion object {
        val RECORD_FIELDS =
            setOf(
                "fundsLineage",
                "marketId",
                "userId",
                "side",
                "orderType",
                "timeInForce",
                "price",
                "initialQuantity",
                "admissionSequence",
                "marketAdmissionSequence",
                "filledQuantity",
                "remainingQuantity",
                "cancelledQuantity",
                "notExecutedQuantity",
                "state",
                "resultStream",
                "lastAffectedResultSequence",
                "financialThrough",
                "quoteBudget",
                "executedQuoteAmount",
                "actualFee",
                "unusedQuoteBudget",
                "terminationReason",
                "referencePrice",
            )
        val GTD_RECORD_FIELDS = RECORD_FIELDS + "expiresAtEpochMillis"
        val STREAM_FIELDS = setOf("matchingLineage", "fundsLineage", "marketId", "ownershipEpoch", "configurationVersion")
    }
}
