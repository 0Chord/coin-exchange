package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyDraft
import com.exchange.core.api.market.application.model.PolicyReview
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyChange
import com.exchange.core.trading.policy.TradingPolicyRelease
import java.math.BigInteger

private const val MAX_COMMAND_BYTES = 262144

internal class PolicyDrafts(
    private val tx: PolicyTransaction,
) {
    fun editDraft(
        id: String,
        draft: PolicyDraft,
        author: String,
    ): PolicyReview {
        require(draft.expectedRevision >= 0 && draft.reason.isNotBlank() && draft.reason.length <= 1024 && '\u0000' !in draft.reason)
        val active = PolicyProjection(tx).head(lock = true).release
        val release = draft.release?.let { PolicyValidation.revise(active, it) }
        val candidate =
            TradingPolicyChange(
                tx.lineage,
                1L,
                id,
                "",
                draft.expectedConfigurationVersion,
                draft.expectedPolicyVersion,
                release,
                draft.members,
                draft.addedMarkets,
            )
        val proposal =
            if (candidate.addedMarkets.isEmpty()) {
                candidate
            } else {
                val hash = planConfiguration(candidate).hash
                val target = requireNotNull(release)
                require(target.configurationHash == active.configurationHash || target.configurationHash == hash)
                candidate.copy(release = target.copy(configurationHash = hash))
            }
        validateChange(active, proposal)
        val canonical = PolicyCodec.encodeChange(proposal)
        val hash = proposalHash(canonical, draft.reason)
        val revision = Math.incrementExact(draft.expectedRevision)
        val prior = readDraft(id)
        if (prior?.revision == revision && prior.sha256 == hash && prior.author == author) return prior
        ensurePolicy((prior?.revision ?: 0L) == draft.expectedRevision, "DRAFT_REVISION_CONFLICT")
        tx.write(
            """insert into policy_draft (venue_id,draft_id,revision,expected_c,expected_p,reason,author,proposal,sha256)
            values (?,?,?,?,?,?,?,?,?)""",
            id,
            revision,
            draft.expectedConfigurationVersion,
            draft.expectedPolicyVersion,
            draft.reason,
            author,
            canonical,
            hash,
        )
        return checkNotNull(readDraft(id))
    }

    private fun proposalHash(
        bytes: ByteArray,
        reason: String,
    ): String = PolicyCodec.hash(("draft-v1:" + PolicyCodec.hash(bytes) + ":" + reason).toByteArray())

    fun readDraft(
        id: String,
        approvedRevision: Long? = null,
    ): PolicyReview? =
        tx.one(
            """select d.*,r.canonical,r.release_hash from policy_draft d join policy_release r
            on d.venue_id=r.venue_id and d.expected_p=r.p
            where d.venue_id=? and d.draft_id=? and d.revision=coalesce(?::bigint,d.revision) order by d.revision desc limit 1""",
            id,
            approvedRevision,
        ) { row ->
            val canonical = row.getBytes("proposal")
            val reason = row.getString("reason")
            val hash = row.getString("sha256")
            check(proposalHash(canonical, reason) == hash)
            val change = PolicyCodec.decodeChange(canonical)
            check(change.lineage == tx.lineage && change.changeId == id && change.changeSeq == 1L && change.previousHash.isEmpty())
            check(
                change.expectedPolicyVersion == row.getLong("expected_p") &&
                    change.expectedConfigurationVersion == row.getLong("expected_c"),
            )
            val revision = row.getLong("revision")
            val draft =
                PolicyDraft(
                    revision - 1,
                    change.expectedConfigurationVersion,
                    change.expectedPolicyVersion,
                    reason,
                    change.release,
                    change.members,
                    change.addedMarkets,
                )
            val previous = PolicyProjection(tx).release(row)
            val effective = draft.release ?: previous
            val assets = effective.assets.associateBy { it.assetId }
            val firstPrices =
                effective.markets.associate { market ->
                    val unit = BigInteger.TEN.pow(assets.getValue(market.baseAssetId).scale)
                    val first =
                        market.bands.first {
                            (it.tick.toBigInteger() * market.executionStep.toBigInteger()) % unit ==
                                BigInteger.ZERO
                        }
                    market.marketId.value to first.fromInclusive.toString()
                }
            val oldRevisions = previous.markets.associate { it.marketId to it.marketRevision }
            val changed = effective.markets.filter { oldRevisions[it.marketId] != it.marketRevision }.map { it.marketId.value }
            val kind =
                when {
                    change.addedMarkets.isNotEmpty() -> "ADD_MARKETS"
                    change.release == null -> "MEMBERS"
                    change.members.isEmpty() -> "POLICY"
                    else -> "POLICY_WITH_MEMBERS"
                }
            PolicyReview(
                id,
                revision,
                hash,
                row.getString("author"),
                reason,
                kind,
                changed,
                change.members.size,
                firstPrices,
                canonical.size,
                MAX_COMMAND_BYTES,
                draft,
            )
        }

    fun approveDraft(
        version: Long?,
        approval: PolicyApproval,
        approver: String,
    ): PolicyApproval {
        val active = PolicyProjection(tx).head(lock = true).release
        val review = requireNotNull(readDraft(approval.draftId))
        ensurePolicy(review.revision == approval.revision && review.sha256 == approval.sha256, "DRAFT_CHANGED")
        ensurePolicy(review.author != approver, "SELF_APPROVAL")
        val release = review.draft.release
        ensurePolicy(version == release?.version, "WRONG_TARGET_VERSION")
        val existing =
            tx.one(
                "select approver from draft_approval where venue_id=? and draft_id=? and revision=?",
                approval.draftId,
                approval.revision,
            ) { it.getString(1) }
        if (existing != null) {
            ensurePolicy(existing == approver, "ALREADY_APPROVED")
            return approval
        }
        val change = review.change(tx.lineage, review.draftId, 1, "")
        validateChange(active, change)
        if (release != null) {
            PolicyReleaseWriter(tx).recordRelease(
                release,
                review.author,
                approver,
                review.reason,
                approval,
                review.draft.addedMarkets,
                active.configurationVersion,
                if (change.addedMarkets.isEmpty()) null else planConfiguration(change),
            )
        }
        tx.write(
            "insert into draft_approval (venue_id,draft_id,revision,approver,target_p) values (?,?,?,?,?)",
            approval.draftId,
            approval.revision,
            approver,
            version,
        )
        return approval
    }

    private fun planConfiguration(change: TradingPolicyChange) =
        requireNotNull(tx.planner) { "runtime configuration is unavailable" }.plan(PolicyHistory(tx).appliedChanges(), change)

    fun validateChange(
        active: TradingPolicyRelease,
        change: TradingPolicyChange,
    ) {
        ensurePolicy(
            active.version == change.expectedPolicyVersion && active.configurationVersion == change.expectedConfigurationVersion,
            "POLICY_CHANGED",
        )
        require(change.release != null || (active.version > 0 && change.members.isNotEmpty()))
        val next = change.release ?: active
        if (change.release != null) {
            require(next.version > active.version && next.parentVersion == active.version)
            PolicyValidation.validate(next)
            ensurePolicy(PolicyValidation.revise(active, next) == next, "MARKET_REVISION_CONFLICT")
        }
        if (change.addedMarkets.isEmpty()) {
            require(next.configurationVersion == active.configurationVersion && next.configurationHash == active.configurationHash)
        } else {
            require(next.configurationVersion == Math.incrementExact(active.configurationVersion))
            require(next.configurationHash == planConfiguration(change).hash)
            val added = next.markets.map { it.marketId }.toSet() - active.markets.map { it.marketId }.toSet()
            require(added == change.addedMarkets.map { it.marketId }.toSet() && added.size == change.addedMarkets.size)
        }
        require(change.members.size <= 1024 && change.members.distinctBy { it.userId }.size == change.members.size)
        val tiers = next.tiers.associateBy { it.tierId }
        val affected = change.members.associateBy { it.userId.value }
        val byteLimit = tx.planner?.maxIdentifierBytes() ?: 256
        for ((user, member) in affected) {
            require(
                user.isNotBlank() && ':' !in user && '\u0000' !in user &&
                    user.encodeToByteArray(throwOnInvalidSequence = true).size <= byteLimit,
            )
            require(member.tierId == null || tiers[member.tierId]?.assignable == true)
            require(member.expectedRevision in 0 until Long.MAX_VALUE)
        }
        val revisions =
            tx
                .many(
                    """select c.user_id,c.member_revision as observed,c.tier_id,a.member_revision as actual,a.tier_id as assigned
                from (select user_id,member_revision,tier_id from member_current where venue_id=?) c
                full join (
                    select distinct on (user_id) user_id,member_revision,tier_id from member_assignment
                    where venue_id=? order by user_id,member_revision desc
                ) a using(user_id)""",
                    tx.venue,
                ) { row ->
                    val revision = row.getLong("observed")
                    val tier = row.getString("tier_id")
                    check(revision > 0 && revision == row.getLong("actual") && tier == row.getString("assigned"))
                    val user = row.getString("user_id")
                    ensurePolicy(tier == null || tier in tiers || user in affected, "TIER_IN_USE")
                    user to revision
                }.toMap()
        require((revisions.keys + affected.keys).size <= (tx.planner?.maxMemberCount() ?: 4096))
        for ((user, member) in affected) {
            ensurePolicy((revisions[user] ?: 0L) == member.expectedRevision, "MEMBER_CHANGED")
        }
    }
}
