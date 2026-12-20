package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.application.model.AppliedPolicy
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.TradingPolicyRelease
import java.sql.ResultSet

internal class PolicyProjection(
    private val tx: PolicyTransaction,
) {
    fun release(row: ResultSet): TradingPolicyRelease {
        val bytes = row.getBytes("canonical")
        check(PolicyCodec.hash(bytes) == row.getString("release_hash"))
        return PolicyCodec.decodeRelease(bytes)
    }

    fun head(
        lock: Boolean = false,
        userId: String? = null,
        appliedOnly: Boolean = false,
    ): AppliedPolicy {
        if (lock) lockHead()
        return checkNotNull(
            tx.one(
                """select r.canonical,r.release_hash,h.p,h.c,h.last_seq,h.last_hash,h.log_position,
                d.change_seq,d.command_hash,d.log_position as applied_position,m.member_revision,m.tier_id
                from (select * from policy_head where venue_id=?) h join policy_release r using(venue_id,p,c)
                left join lateral (
                   select change_seq,command_hash,log_position,p,c from policy_decision
                   where venue_id=h.venue_id and lineage=h.lineage and outcome='APPLIED'
                   order by change_seq desc limit 1
                ) d on true
                left join lateral (
                   select change_seq,command_hash,log_position from policy_decision
                   where venue_id=h.venue_id and lineage=h.lineage order by change_seq desc limit 1
                ) latest on true
                left join member_current m on m.venue_id=h.venue_id and m.user_id=?
                left join lateral (
                   select member_revision,tier_id from member_assignment
                   where venue_id=h.venue_id and user_id=? order by member_revision desc limit 1
                ) a on true
                where h.lineage=?
                and h.last_seq=coalesce(latest.change_seq,0) and h.last_hash=coalesce(latest.command_hash,'')
                and h.log_position=coalesce(latest.log_position,0)
                and (h.p=d.p and h.c=d.c or d.p is null and r.parent_p is null)
                and m.member_revision is not distinct from a.member_revision and m.tier_id is not distinct from a.tier_id""",
                userId,
                userId,
                tx.lineage,
            ) { row ->
                val release = release(row)
                check(release.version == row.getLong("p") && release.configurationVersion == row.getLong("c"))
                AppliedPolicy(
                    release,
                    row.getLong("member_revision"),
                    row.getString("tier_id"),
                    row.getLong(if (appliedOnly) "change_seq" else "last_seq"),
                    row.getLong(if (appliedOnly) "applied_position" else "log_position"),
                    tx.lineage,
                    row.getString(if (appliedOnly) "command_hash" else "last_hash").orEmpty(),
                )
            },
        )
    }

    private fun lockHead() {
        check(tx.one("select 1 from policy_head where venue_id=? and lineage=? for update", tx.lineage) { true } == true)
    }

    fun progress(
        consumer: String,
        seq: Long,
        version: Long,
        position: Long,
        hash: String,
    ) {
        val changed =
            tx.write(
                """insert into publication_progress as prior values (?,?,?,?,?,?,?)
                on conflict (venue_id,lineage,consumer) do update set change_seq=excluded.change_seq,p=excluded.p,
                log_position=excluded.log_position,sha256=excluded.sha256
                where coalesce(excluded.change_seq,0) > coalesce(prior.change_seq,0) and excluded.p >= prior.p
                    and (prior.consumer='PRIVATE' or excluded.p > prior.p or prior.sha256=excluded.sha256)
                   or excluded.change_seq is not distinct from prior.change_seq and prior.sha256=excluded.sha256 and excluded.p=prior.p""",
                tx.lineage,
                consumer,
                seq.takeIf { it > 0 },
                version,
                position,
                hash,
            )
        ensurePolicy(changed == 1, "PUBLICATION_CONFLICT")
    }
}
