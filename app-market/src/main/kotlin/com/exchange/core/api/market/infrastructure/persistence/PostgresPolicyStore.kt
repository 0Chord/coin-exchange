package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.application.model.AppliedPolicy
import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyReview
import com.exchange.core.api.market.application.model.PolicyStatus
import com.exchange.core.api.market.application.port.PolicyConfigurationPlanner
import com.exchange.core.api.market.application.port.PolicyDelivery
import com.exchange.core.api.market.application.port.PolicyStore
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.TradingPolicyRelease

class PostgresPolicyStore(
    writer: MarketConfigurationDatabaseSettings,
    venue: String,
    lineage: String,
    relay: MarketConfigurationDatabaseSettings = writer,
    planner: PolicyConfigurationPlanner? = null,
) : PolicyStore {
    private val writer = PolicyDatabase(writer, venue, lineage, planner)
    private val relay = PolicyDatabase(relay, venue, lineage, planner)

    init {
        require(venue.isNotBlank() && lineage.isNotBlank())
    }

    fun initialize(
        seed: TradingPolicyRelease,
        assignments: List<PolicyAssignment>,
    ) {
        writer.transaction {
            one("select pg_advisory_xact_lock(hashtextextended(?,0))") { true }
            val existing =
                one("select release_hash,canonical from policy_release where venue_id=? and parent_p is null") {
                    PolicyProjection(this).release(it)
                }
            if (existing != null) {
                ensurePolicy(PolicyCodec.encodeRelease(existing).contentEquals(PolicyCodec.encodeRelease(seed)), "WRONG_SEED")
                PolicyProjection(this).head()
                return@transaction
            }
            PolicyReleaseWriter(this).recordRelease(
                seed,
                "bootstrap",
                "bootstrap",
                "Initial market configuration",
                null,
                assignments,
                null,
                planner?.plan(emptyList(), null),
            )
            write("insert into policy_head(venue_id,lineage,c,p) values (?,?,?,?)", lineage, seed.configurationVersion, seed.version)
        }
    }

    fun appliedChanges() = writer.transaction { PolicyHistory(this).appliedChanges() }

    fun appliedConfigurationVersion(): Long =
        writer.transaction {
            checkNotNull(one("select c from policy_head where venue_id=? and lineage=?", lineage) { it.getLong(1) })
        }

    override fun active(): TradingPolicyRelease = applied().release

    fun applied(): AppliedPolicy = writer.transaction { PolicyProjection(this).head(appliedOnly = true) }

    fun current(userId: String): AppliedPolicy = writer.transaction { PolicyProjection(this).head(userId = userId, appliedOnly = true) }

    fun publishCurrent(publish: (AppliedPolicy) -> String) {
        relay.transaction {
            val proof = PolicyProjection(this).head(lock = true, appliedOnly = true)
            if (proof.changeSeq > 0 && proof.release.version > 0) {
                PolicyProjection(this).progress("PUBLIC", proof.changeSeq, proof.release.version, proof.logPosition, publish(proof))
            }
        }
    }

    fun publishCurrentOrSeed(publish: (AppliedPolicy, String?) -> String) {
        relay.transaction {
            val proof = PolicyProjection(this).head(lock = true, appliedOnly = true)
            val knownHash =
                one(
                    """select p,change_seq,sha256 from publication_progress
                    where venue_id=? and lineage=? and consumer='PUBLIC'""",
                    lineage,
                ) { row ->
                    val version = row.getLong("p")
                    ensurePolicy(version <= proof.release.version && row.getLong("change_seq") <= proof.changeSeq, "STALE_PUBLICATION")
                    row.getString("sha256").takeIf { version == proof.release.version }
                }
            val hash = publish(proof, knownHash)
            PolicyProjection(this).progress("PUBLIC", proof.changeSeq, proof.release.version, proof.logPosition, hash)
        }
    }

    fun published(
        proof: AppliedPolicy,
        publicHash: String,
    ) {
        relay.transaction {
            ensurePolicy(proof == PolicyProjection(this).head(lock = true, appliedOnly = true) && proof.changeSeq > 0, "STALE_PUBLICATION")
            PolicyProjection(this).progress("PUBLIC", proof.changeSeq, proof.release.version, proof.logPosition, publicHash)
        }
    }

    override fun edit(
        id: String,
        draft: PolicyDraft,
        author: String,
    ): PolicyReview = writer.transaction { PolicyDrafts(this).editDraft(id, draft, author) }

    override fun validate(id: String): PolicyReview =
        writer.transaction {
            val review = PolicyDrafts(this).readDraft(id) ?: throw NoSuchElementException()
            PolicyDrafts(this).validateChange(PolicyProjection(this).head().release, review.change(lineage, id, 1, ""))
            review
        }

    override fun approve(
        version: Long?,
        approval: PolicyApproval,
        approver: String,
    ): PolicyApproval = writer.transaction { PolicyDrafts(this).approveDraft(version, approval, approver) }

    override fun hasMembers(request: PolicyCommandKey): Boolean =
        writer.transaction {
            one(
                "select proposal from policy_draft where venue_id=? and draft_id=? and revision=?",
                request.draftId,
                request.revision,
            ) { row -> PolicyCodec.decodeChange(row.getBytes("proposal")).members.isNotEmpty() } ?: throw NoSuchElementException()
        }

    override fun request(
        id: String,
        request: PolicyCommandKey,
        requester: String,
    ): PolicyStatus = writer.transaction { PolicyOutbox(this).enqueue(id, request, requester) }

    override fun status(id: String): PolicyStatus = writer.transaction { PolicyOutbox(this).readStatus(id) }

    override fun abort(
        id: String,
        actor: String,
    ): PolicyStatus =
        writer.transaction {
            write(
                """with target as (select ?::text as venue) update policy_outbox set abort_by=coalesce(abort_by,?)
                from target where venue_id=venue and lineage=? and change_id=? and stage in ('REGISTERED','PREPARING','UNCONFIRMED')""",
                actor,
                lineage,
                id,
            )
            PolicyOutbox(this).readStatus(id)
        }

    fun relay(delivery: PolicyDelivery): Boolean {
        val pending = relay.transaction { PolicyOutbox(this).lease() } ?: return false
        try {
            val decision = delivery.deliver(pending.change, pending.abort)
            relay.transaction {
                if (decision != null) {
                    PolicyDecisionWriter(this).recordDecision(pending, decision)
                } else {
                    PolicyOutbox(this).unconfirmed(pending)
                }
            }
        } catch (failure: Exception) {
            try {
                relay.transaction { PolicyOutbox(this).unconfirmed(pending) }
            } catch (secondary: Exception) {
                failure.addSuppressed(secondary)
            }
            throw failure
        }
        return true
    }
}
