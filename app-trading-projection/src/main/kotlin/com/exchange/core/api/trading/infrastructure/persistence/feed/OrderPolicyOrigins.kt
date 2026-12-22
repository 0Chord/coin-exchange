package com.exchange.core.api.trading.infrastructure.persistence.feed

import com.exchange.core.api.trading.application.model.order.OrderPolicyEvidence
import com.exchange.core.api.trading.infrastructure.codec.query.OrderQuerySourceCodec
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.protocol.dispatch.FundsOrderDispatch

internal class OrderPolicyOrigins(
    private val session: OrderFeedSession,
) {
    private val codecs = listOf(OrderQuerySourceCodec(1), OrderQuerySourceCodec(2))

    fun codec(input: FundsOrderDispatch): OrderQuerySourceCodec = codecs[input.inputContractVersion - 1]

    fun record(origin: FundsOrderDispatch) {
        val policy = OrderPolicyEvidence.from(origin.context) ?: return
        val stamp = policy.stamp
        session.jdbc.update(
            """
            insert into order_query.order_policy_origin
                (namespace, admission_sequence, market_id, order_id, configuration_version, policy_version,
                 market_revision, member_revision, tier_id, assigned, schedule_id, schedule_version, maker_ppm,
                 taker_ppm, release_hash, configuration_hash, terms_hash, canonical_context)
            values (:namespace, :admission, :market, :order, :configuration, :policy, :marketRevision,
                    :memberRevision, :tier, :assigned, :schedule, :version, :maker, :taker, :releaseHash,
                    :configurationHash, :termsHash, :context)
            """.trimIndent(),
            session.parameters +
                mapOf(
                    "admission" to origin.admissionSequence,
                    "market" to origin.order.marketId.value,
                    "order" to origin.order.orderId.value,
                    "configuration" to stamp.configurationVersion,
                    "policy" to stamp.policyVersion,
                    "marketRevision" to stamp.marketRevision,
                    "memberRevision" to stamp.memberRevision,
                    "tier" to stamp.tierId,
                    "assigned" to stamp.assigned,
                    "schedule" to stamp.scheduleId,
                    "version" to policy.scheduleVersion,
                    "maker" to policy.makerPpm,
                    "taker" to policy.takerPpm,
                    "releaseHash" to stamp.releaseHash,
                    "configurationHash" to stamp.configurationHash,
                    "termsHash" to stamp.termsHash,
                    "context" to PolicyCodec.encodeContext(origin.context),
                ),
        )
    }

    fun requireAdmitted(origins: List<FundsOrderDispatch>) {
        val sequences = origins.map { it.admissionSequence }.distinct()
        val receipts =
            session.jdbc
                .query(
                    """select source_sequence, canonical_payload from order_query.source_receipt
                   where namespace=:namespace and source_kind='ADMISSION' and source_key='funds'
                     and source_sequence in (:sequences)""",
                    session.parameters + ("sequences" to sequences),
                ) { row, _ -> row.getLong(1) to row.getBytes(2) }
                .toMap()
        for (origin in origins) {
            val initial =
                origin.cancel?.let { origin.copy(dispatchSequence = it.targetInputSequence, cancel = null) } ?: origin
            val canonical = codec(initial).admissionBytes(0, initial)
            require(canonical.contentEquals(receipts[initial.admissionSequence])) { "result differs from original funds approval" }
        }
    }
}
