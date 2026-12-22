package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.trading.policy.PolicyDecision
import com.exchange.core.trading.policy.PolicyOutcome

internal class PolicyDecisionWriter(
    private val tx: PolicyTransaction,
) {
    fun recordDecision(
        lease: PolicyLease,
        decision: PolicyDecision,
    ) {
        val change = lease.change
        val seq = decision.changeSeq
        val applied = decision.outcome == PolicyOutcome.APPLIED
        val target = if (applied) change.release else null
        ensurePolicy(
            seq == change.changeSeq && decision.changeId == change.changeId && lease.hash == decision.commandHash &&
                decision.configurationVersion == (target?.configurationVersion ?: change.expectedConfigurationVersion) &&
                decision.policyVersion == (target?.version ?: change.expectedPolicyVersion),
            "DECISION_CONFLICT",
        )
        val active = PolicyProjection(tx).head(lock = true)
        if (seq <= active.changeSeq) {
            val stored =
                tx.one(
                    "select * from policy_decision where venue_id=? and lineage=? and change_seq=?",
                    tx.lineage,
                    seq,
                ) { row ->
                    PolicyDecision(
                        seq,
                        row.getString("change_id"),
                        row.getString("command_hash"),
                        PolicyOutcome.valueOf(row.getString("outcome")),
                        row.getLong("log_position"),
                        row.getLong("c"),
                        row.getLong("p"),
                        row.getString("reason"),
                    )
                }
            ensurePolicy(decision == stored, "DECISION_CONFLICT")
            return
        }
        ensurePolicy(
            seq == active.changeSeq + 1 && decision.logPosition > active.logPosition && change.previousHash == active.commandHash &&
                active.release.version == change.expectedPolicyVersion &&
                active.release.configurationVersion == change.expectedConfigurationVersion,
            "DECISION_GAP",
        )
        tx.write(
            """insert into policy_decision
            (venue_id,lineage,change_seq,change_id,command_hash,outcome,log_position,c,p,reason) values (?,?,?,?,?,?,?,?,?,?)""",
            tx.lineage,
            seq,
            decision.changeId,
            lease.hash,
            decision.outcome.name,
            decision.logPosition,
            decision.configurationVersion,
            decision.policyVersion,
            decision.reason,
        )
        if (applied && change.members.isNotEmpty()) {
            tx.batch(
                "insert into member_assignment values (?,?,?,?,?,?,?)",
                change.members.map {
                    listOf(
                        it.userId.value,
                        it.expectedRevision + 1,
                        it.tierId,
                        change.changeId,
                        decision.policyVersion,
                        decision.logPosition,
                    )
                },
            )
            val updated =
                tx.write(
                    """insert into member_current as prior
                    select venue_id,user_id,member_revision,tier_id from member_change
                    where venue_id=? and change_id=?
                    on conflict (venue_id,user_id) do update set
                        member_revision=excluded.member_revision,tier_id=excluded.tier_id
                    where excluded.member_revision=prior.member_revision+1""",
                    change.changeId,
                )
            ensurePolicy(updated == change.members.size, "MEMBER_REVISION_CONFLICT")
        }
        val advanced =
            tx.write(
                """with scope as (select ?::text as venue)
                update policy_head set c=?,p=?,last_seq=?,last_hash=?,log_position=?
                from scope where venue_id=venue and lineage=? and last_seq=?""",
                decision.configurationVersion,
                decision.policyVersion,
                seq,
                lease.hash,
                decision.logPosition,
                tx.lineage,
                seq - 1,
            )
        check(advanced == 1)
        PolicyProjection(tx).progress("PRIVATE", seq, decision.policyVersion, decision.logPosition, lease.hash)
        val completed =
            tx.write(
                """with scope as (select ?::text as venue)
                update policy_outbox set stage=?,lease_until=null from scope
                where venue_id=venue and lineage=? and change_seq=? and command_hash=?""",
                decision.outcome.name,
                tx.lineage,
                seq,
                lease.hash,
            )
        check(completed == 1)
    }
}
