package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.application.model.PolicyCommandKey
import com.exchange.core.api.market.application.model.PolicyStatus
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.TradingPolicyChange

internal class PolicyOutbox(
    private val tx: PolicyTransaction,
) {
    fun enqueue(
        id: String,
        request: PolicyCommandKey,
        requester: String,
    ): PolicyStatus {
        val active = PolicyProjection(tx).head(lock = true)
        val repeated =
            tx.one("select * from change_request where venue_id=? and change_id=?", id) { row ->
                PolicyCommandKey(
                    row.getString("draft_id"),
                    row.getLong("revision"),
                    row.getString("sha256"),
                    row.getLong("expected_c"),
                    row.getLong("expected_p"),
                    row.getString("kind"),
                )
            }
        if (repeated != null) {
            ensurePolicy(repeated == request, "CHANGE_CONTENT_CONFLICT")
            return readStatus(id)
        }
        val review = PolicyDrafts(tx).readDraft(request.draftId) ?: throw NoSuchElementException()
        val approved =
            tx.one(
                "select 1 from draft_approval where venue_id=? and draft_id=? and revision=?",
                request.draftId,
                request.revision,
            ) { true }
        ensurePolicy(
            approved == true && review.sha256 == request.sha256 && review.revision == request.revision &&
                request.kind == review.kind && request.expectedPolicyVersion == review.draft.expectedPolicyVersion &&
                request.expectedConfigurationVersion == review.draft.expectedConfigurationVersion,
            "APPROVAL_REQUIRED",
        )
        val seq = Math.incrementExact(active.changeSeq)
        val change = review.change(tx.lineage, id, seq, active.commandHash)
        PolicyDrafts(tx).validateChange(active.release, change)
        val bytes = PolicyCodec.encodeChange(change)
        val hash = PolicyCodec.hash(bytes)
        tx.write(
            """insert into change_request
            (venue_id,change_id,kind,draft_id,revision,sha256,expected_c,expected_p,requester) values (?,?,?,?,?,?,?,?,?)""",
            id,
            request.kind,
            request.draftId,
            request.revision,
            request.sha256,
            request.expectedConfigurationVersion,
            request.expectedPolicyVersion,
            requester,
        )
        tx.batch(
            "insert into member_change values (?,?,?,?,?,?)",
            change.members.map { listOf(id, it.userId.value, it.expectedRevision, it.expectedRevision + 1L, it.tierId) },
        )
        tx.write(
            """insert into policy_outbox(venue_id,lineage,change_seq,change_id,previous_hash,command_hash,command)
            values (?,?,?,?,?,?,?)""",
            tx.lineage,
            seq,
            id,
            active.commandHash,
            hash,
            bytes,
        )
        return readStatus(id)
    }

    fun readStatus(id: String): PolicyStatus =
        tx.one(
            """select o.*,r.kind,r.expected_c,r.expected_p,a.target_p,d.c,d.p,d.log_position,d.reason,pr.change_seq public_seq
            from policy_outbox o join change_request r using(venue_id,change_id)
            join draft_approval a using(venue_id,draft_id,revision)
            left join policy_decision d on d.venue_id=o.venue_id and d.lineage=o.lineage and d.change_seq=o.change_seq
            left join publication_progress pr on pr.venue_id=o.venue_id and pr.lineage=o.lineage and pr.consumer='PUBLIC'
            where o.venue_id=? and o.lineage=? and o.change_id=?""",
            tx.lineage,
            id,
        ) { row ->
            val seq = row.getLong("change_seq")
            val publicSeq = row.getObject("public_seq") as Long?
            val stage = row.getString("stage")
            PolicyStatus(
                id,
                row.getString("kind"),
                if (stage == "APPLIED" &&
                    (row.getString("kind") == "MEMBERS" || (publicSeq != null && publicSeq >= seq))
                ) {
                    "PUBLISHED"
                } else {
                    stage
                },
                row.getLong("expected_c"),
                row.getLong("expected_p"),
                row.getObject("target_p") as Long?,
                row.getObject("c") as Long?,
                row.getObject("p") as Long?,
                seq,
                row.getString("command_hash"),
                row.getObject("log_position") as Long?,
                publicSeq,
                row.getLong("attempts"),
                row.getString("abort_by") != null,
                row.getString("reason"),
            )
        } ?: throw NoSuchElementException()

    fun lease(): PolicyLease? =
        tx.one(
            """with pending as (
                select venue_id,lineage,change_seq from policy_outbox
                where venue_id=? and lineage=? and stage in ('REGISTERED','PREPARING','UNCONFIRMED')
                    and (lease_until is null or lease_until <= clock_timestamp())
                for update skip locked
            ) update policy_outbox o set lease_until=clock_timestamp()+interval '30 seconds',
                stage='PREPARING',attempts=attempts+1
                from pending where o.venue_id=pending.venue_id and o.lineage=pending.lineage and o.change_seq=pending.change_seq
                returning o.*""",
            tx.lineage,
        ) { row ->
            val bytes = row.getBytes("command")
            val hash = row.getString("command_hash")
            check(PolicyCodec.hash(bytes) == hash)
            val change = PolicyCodec.decodeChange(bytes)
            check(change.lineage == tx.lineage && change.changeSeq == row.getLong("change_seq"))
            check(change.changeId == row.getString("change_id") && change.previousHash == row.getString("previous_hash"))
            verifyApproved(change)
            PolicyLease(change, hash, row.getLong("attempts"), row.getString("abort_by") != null)
        }

    fun unconfirmed(lease: PolicyLease) {
        tx.write(
            """update policy_outbox set stage='UNCONFIRMED',lease_until=null
            where venue_id=? and lineage=? and change_seq=? and attempts=? and stage='PREPARING'""",
            tx.lineage,
            lease.change.changeSeq,
            lease.attempt,
        )
    }

    private fun verifyApproved(change: TradingPolicyChange) {
        val active = PolicyProjection(tx).head()
        check(change.changeSeq == Math.incrementExact(active.changeSeq) && change.previousHash == active.commandHash)
        check(change.expectedConfigurationVersion == active.release.configurationVersion)
        check(change.expectedPolicyVersion == active.release.version)
        checkNotNull(
            tx.one(
                """select q.*,a.target_p,a.approver,r.canonical,r.release_hash,r.author,
                r.draft_id as release_draft,r.draft_revision as release_revision,r.approver as release_approver
                from change_request q join draft_approval a using(venue_id,draft_id,revision)
                left join policy_release r on r.venue_id=q.venue_id and r.p=a.target_p
                where q.venue_id=? and q.change_id=?""",
                change.changeId,
            ) { row ->
                val draft = checkNotNull(PolicyDrafts(tx).readDraft(row.getString("draft_id"), row.getLong("revision")))
                check(draft.author != row.getString("approver") && draft.sha256 == row.getString("sha256"))
                check(
                    row.getLong("expected_c") == change.expectedConfigurationVersion &&
                        row.getLong("expected_p") == change.expectedPolicyVersion,
                )
                check(draft.kind == row.getString("kind"))
                check(draft.change(tx.lineage, change.changeId, change.changeSeq, change.previousHash) == change)
                val release = change.release
                check(release?.version == row.getObject("target_p") as Long?)
                if (release != null) {
                    check(row.getString("release_draft") == draft.draftId && row.getLong("release_revision") == draft.revision)
                    check(row.getString("author") == draft.author && row.getString("release_approver") == row.getString("approver"))
                    check(PolicyProjection(tx).release(row) == release)
                }
                true
            },
        )
        val approvedMembers = change.members.associateBy { it.userId.value }
        val members =
            tx.many(
                "select user_id,expected_revision,tier_id from member_change where venue_id=? and change_id=?",
                change.changeId,
            ) { row ->
                val member = checkNotNull(approvedMembers[row.getString("user_id")])
                check(member.expectedRevision == row.getLong("expected_revision") && member.tierId == row.getString("tier_id"))
            }
        check(members.size == approvedMembers.size)
    }
}
