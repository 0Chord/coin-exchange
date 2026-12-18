package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.TradingPolicyChange

internal class PolicyHistory(
    private val tx: PolicyTransaction,
) {
    fun appliedChanges(): List<TradingPolicyChange> {
        val target = PolicyProjection(tx).head()
        var sequence = 0L
        var position = 0L
        var previous = ""
        var version = 0L
        var configuration = checkNotNull(tx.one("select c from policy_release where venue_id=? and parent_p is null") { it.getLong(1) })
        val changes = mutableListOf<TradingPolicyChange>()
        tx.many(
            """select d.*,o.previous_hash,
             case when d.c<>r.expected_c then o.command end as plan,
             case when d.c<>r.expected_c then t.canonical end as topology,
             t.parent_c,t.topology_hash,r.kind,r.expected_c,r.expected_p
             from policy_decision d
             join policy_outbox o using(venue_id,lineage,change_seq,change_id,command_hash)
             join change_request r using(venue_id,change_id)
             join topology_release t on t.venue_id=d.venue_id and t.c=d.c and t.lineage=d.lineage
             where d.venue_id=? and d.lineage=? and d.change_seq<=? order by d.change_seq""",
            tx.lineage,
            target.changeSeq,
        ) { row ->
            sequence++
            check(sequence == row.getLong("change_seq") && previous == row.getString("previous_hash"))
            check(configuration == row.getLong("expected_c") && version == row.getLong("expected_p"))
            check(row.getLong("log_position") > position)
            val hash = row.getString("command_hash")
            val applied = row.getString("outcome") == "APPLIED"
            val next = row.getLong("c")
            if (next != configuration) {
                check(applied && row.getString("kind") == "ADD_MARKETS" && next == configuration + 1)
                check(row.getLong("parent_c") == configuration)
                val bytes = row.getBytes("plan")
                check(PolicyCodec.hash(bytes) == hash)
                val change = PolicyCodec.decodeChange(bytes)
                check(change.lineage == tx.lineage && change.changeSeq == sequence && change.changeId == row.getString("change_id"))
                check(change.expectedConfigurationVersion == configuration && change.expectedPolicyVersion == version)
                check(change.previousHash == previous && change.addedMarkets.isNotEmpty())
                val release = checkNotNull(change.release)
                check(release.configurationVersion == next && release.version == row.getLong("p"))
                check(
                    release.configurationHash == row.getString("topology_hash") &&
                        PolicyCodec.hash(row.getBytes("topology")) == release.configurationHash,
                )
                changes += change
            }
            check(if (applied) row.getLong("p") >= version else row.getLong("p") == version)
            version = row.getLong("p")
            configuration = next
            previous = hash
            position = row.getLong("log_position")
        }
        check(sequence == target.changeSeq && position == target.logPosition && previous == target.commandHash)
        check(version == target.release.version && configuration == target.release.configurationVersion)
        return changes
    }
}
