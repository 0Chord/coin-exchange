package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.OrderQueryLifecycle
import com.exchange.core.api.trading.application.port.OrderQueryInconsistentException
import org.springframework.transaction.support.TransactionSynchronizationManager

/** 자산 소수 자릿수를 먼저 확정하고, 전환 중 기존 마켓 목록을 다시 게시하지 않도록 활성 구성을 잠금 안에서 대조한다. */
internal class CatalogPublication(
    private val session: OrderFeedSession,
) {
    fun publishCatalogIfCurrent(
        sourceIdentity: String,
        markets: Set<String>,
        assetScales: Map<String, Int>,
        publish: () -> Unit,
    ) {
        val consumerId = session.subscription?.consumerId ?: return
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "catalog publication requires its own transactions" }
        val newlyBound =
            session.query.withTransaction {
                if (!catalogIsCurrent(consumerId, sourceIdentity, markets)) return@withTransaction false
                val stored = publishedAssetScales()
                requireSamePublishedScales(stored, assetScales)
                val missing = assetScales.filterKeys { it !in stored }
                if (missing.isEmpty()) {
                    publish()
                } else {
                    session.jdbc.batchUpdate(
                        """
                        insert into order_query.published_asset_scale(namespace, asset_id, scale)
                        values (:namespace, :asset, :scale)
                        """.trimIndent(),
                        missing.entries
                            .map { (asset, scale) ->
                                session.parameters + mapOf("asset" to asset, "scale" to scale)
                            }.toTypedArray(),
                    )
                }
                missing.isNotEmpty()
            }
        if (newlyBound) {
            session.query.withTransaction {
                if (catalogIsCurrent(consumerId, sourceIdentity, markets)) {
                    check(publishedAssetScales() == assetScales) { "published asset scale binding disappeared" }
                    publish()
                }
            }
        }
    }

    fun verifyActivationAssetScales(
        sourceIdentities: Set<String>,
        requiredPreviousAssets: Set<String>,
        candidateScales: Map<String, Int>,
    ) {
        session.query.withTransaction {
            session.query.lockSupportedMarkets()
            val sourceIdentity =
                session.jdbc
                    .query(
                        "select configuration_payload ->> 'sourceIdentity' from order_query.feed_consumer where namespace = :namespace",
                        session.parameters,
                    ) { row, _ -> row.getString(1) }
                    .singleOrNull()
            if (sourceIdentity == null || sourceIdentity !in sourceIdentities) {
                throw OrderQueryInconsistentException("activation asset scale source identity differs")
            }
            requirePublishedAssetScales(requiredPreviousAssets, candidateScales)
        }
    }

    fun requirePublishedAssetScales(
        requiredPreviousAssets: Set<String>,
        candidateScales: Map<String, Int>,
    ) {
        val stored = publishedAssetScales()
        if (!stored.keys.containsAll(requiredPreviousAssets)) {
            throw OrderQueryInconsistentException("previous asset scale has not been durably published")
        }
        requireSamePublishedScales(stored, candidateScales)
    }

    private fun publishedAssetScales(): Map<String, Int> =
        session.jdbc
            .query(
                "select asset_id, scale from order_query.published_asset_scale where namespace = :namespace",
                session.parameters,
            ) { row, _ -> row.getString("asset_id") to row.getInt("scale") }
            .toMap()

    private fun requireSamePublishedScales(
        stored: Map<String, Int>,
        requested: Map<String, Int>,
    ) {
        if (stored.any { (asset, scale) -> requested[asset] != scale }) {
            throw OrderQueryInconsistentException("published asset scale differs")
        }
    }

    private fun catalogIsCurrent(
        consumerId: String,
        sourceIdentity: String,
        markets: Set<String>,
    ): Boolean {
        if (session.query.lockSupportedMarkets() != markets ||
            session.query.lockedProgress().lifecycle != OrderQueryLifecycle.READY
        ) {
            return false
        }
        return session.jdbc.queryForObject(
            """
            select exists (
                select 1 from order_query.feed_consumer
                where namespace = :namespace and consumer_id = :consumer
                  and initial_sources_verified and bootstrap_complete
                  and configuration_payload ->> 'sourceIdentity' = :source
            )
            """.trimIndent(),
            session.parameters + mapOf("consumer" to consumerId, "source" to sourceIdentity),
            Boolean::class.javaObjectType,
        ) == true
    }
}
