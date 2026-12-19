package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.feed.OrderQueryMarketActivation
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.result.MatchingResultStream
import com.exchange.core.trading.request.topology.TradingMarketContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class FeedRegistration(
    private val session: OrderFeedSession,
    private val catalog: CatalogPublication,
    private val mapper: JsonMapper,
) {
    fun initialize(
        consumerId: String,
        streams: Map<String, MatchingResultStream>,
        contexts: Map<String, TradingMarketContext>,
        sourceIdentity: String?,
        settlementEnabled: Boolean,
        activation: OrderQueryMarketActivation?,
    ) {
        require(consumerId.isNotBlank() && consumerId.length <= 256 && consumerId.none(Character::isISOControl))
        require(sourceIdentity == null || sourceIdentity.matches(Regex("[a-f0-9]{64}")))
        require(activation == null || (settlementEnabled && sourceIdentity != null && activation.previousSourceIdentities.isNotEmpty()))
        require(streams.isNotEmpty() && streams.keys == contexts.keys && streams.keys.containsAll(session.query.namespace.markets))
        streams.forEach { (market, stream) ->
            require(stream.marketId.value == market && stream.fundsLineage == session.query.namespace.fundsLineage)
            require(contexts.getValue(market).market.marketId == stream.marketId)
        }
        val subscription = FeedSubscription(consumerId, streams, contexts, settlementEnabled)
        val configuration = configuration(subscription, sourceIdentity)
        val initializeProjection = {
            session.query.withTransaction {
                if (activation == null) session.query.initialize() else session.query.initializeForMarketActivation()
                val storedMarkets = session.query.lockSupportedMarkets()
                if (activation != null) catalog.requirePublishedAssetScales(activation.requiredPreviousAssetScales, activation.assetScales)
                registerConsumer(subscription, configuration, activation, storedMarkets)
                session.query.lockedProgress()
                initializeStreams(subscription.streams.keys)
            }
        }
        if (activation == null) session.guarded(initializeProjection) else initializeProjection()
        session.activate(subscription)
    }

    private fun configuration(
        subscription: FeedSubscription,
        sourceIdentity: String?,
    ): String {
        val sourceConfiguration =
            mutableMapOf<String, Any?>(
                "streams" to subscription.streams.toSortedMap(),
                "contexts" to subscription.contexts.toSortedMap(),
                "sourceIdentity" to sourceIdentity,
            )
        if (subscription.settlementEnabled) sourceConfiguration["settlementEnabled"] = true
        val payload: ObjectNode = mapper.valueToTree(sourceConfiguration)
        for ((id, context) in subscription.contexts) {
            require(context.stamp == null && !context.market.rules.isPublished && context.market.entryStep == context.market.quantityStep)
            val source = payload.path("contexts").path(id) as ObjectNode
            source.remove("stamp")
            val market = source.path("market") as ObjectNode
            market.remove("entryStep")
            market.remove("rules")
            val rules = context.market.rules
            if (rules.isConfigured) market.put("initialOrderRules", PolicyCodec.encodeInitialRules(rules).toHexString())
        }
        return mapper.writeValueAsString(payload)
    }

    private fun registerConsumer(
        subscription: FeedSubscription,
        configuration: String,
        activation: OrderQueryMarketActivation?,
        storedMarkets: Set<String>,
    ) {
        val configurationParameters = session.parameters + mapOf("consumer" to subscription.consumerId, "configuration" to configuration)
        session.jdbc.update(
            """
            insert into order_query.feed_consumer(namespace, consumer_id, configuration_payload)
            values (:namespace, :consumer, cast(:configuration as jsonb)) on conflict (namespace) do nothing
            """.trimIndent(),
            configurationParameters,
        )
        val storedConfiguration =
            session.jdbc.queryForObject(
                """
                select configuration_payload::text from order_query.feed_consumer
                where namespace = :namespace and consumer_id = :consumer
                """.trimIndent(),
                configurationParameters,
                String::class.java,
            )
        val registered = mapper.readTree(checkNotNull(storedConfiguration))
        val desired = mapper.readTree(configuration)
        if (registered == desired) {
            require(storedMarkets == session.query.namespace.markets) { "stored query markets differ from the current configuration" }
            return
        }

        validateMarketAddition(registered, desired, storedMarkets, activation, subscription.settlementEnabled)
        updateMarkets(configurationParameters)
    }

    private fun validateMarketAddition(
        registered: JsonNode,
        desired: JsonNode,
        storedMarkets: Set<String>,
        activation: OrderQueryMarketActivation?,
        settlementEnabled: Boolean,
    ) {
        require(
            activation != null && registered.path("sourceIdentity").isString &&
                registered.path("sourceIdentity").asString() in activation.previousSourceIdentities &&
                registered.path("settlementEnabled").asBoolean(false) && settlementEnabled &&
                storedMarkets.size < session.query.namespace.markets.size &&
                session.query.namespace.markets
                    .containsAll(storedMarkets),
        ) { "source identity differs from the durable checkpoint" }
        require(
            registered.path("streams").size() == storedMarkets.size &&
                registered.path("contexts").size() == storedMarkets.size &&
                storedMarkets.all { market ->
                    registered.path("streams").path(market) == desired.path("streams").path(market) &&
                        registered.path("contexts").path(market) == desired.path("contexts").path(market)
                },
        ) { "existing order query market assignment changed" }
        val previousProgress =
            session.jdbc.queryForList(
                "select market_id from order_query.feed_stream where namespace = :namespace",
                session.parameters,
                String::class.java,
            )
        require(previousProgress.toSet() == storedMarkets) { "stored stream checkpoints differ from the active markets" }
    }

    private fun updateMarkets(configurationParameters: Map<String, String>) {
        session.query.addActivatedMarkets()
        session.jdbc.update(
            """
            update order_query.feed_consumer
            set configuration_payload = cast(:configuration as jsonb),
                initial_sources_verified = false, bootstrap_complete = false
            where namespace = :namespace and consumer_id = :consumer
            """.trimIndent(),
            configurationParameters,
        )
    }

    private fun initializeStreams(markets: Set<String>) {
        markets.forEach { market ->
            session.jdbc.update(
                """
                insert into order_query.feed_stream(namespace, market_id) values (:namespace, :market)
                on conflict (namespace, market_id) do nothing
                """.trimIndent(),
                session.parameters + ("market" to market),
            )
        }
    }
}
