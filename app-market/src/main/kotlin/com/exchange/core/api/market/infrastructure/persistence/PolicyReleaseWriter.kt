package com.exchange.core.api.market.infrastructure.persistence

import com.exchange.core.api.market.application.model.PolicyApproval
import com.exchange.core.api.market.application.model.PolicyConfiguration
import com.exchange.core.trading.policy.PolicyAssignment
import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyMarket
import com.exchange.core.trading.policy.PolicyValidation
import com.exchange.core.trading.policy.TradingPolicyRelease

internal class PolicyReleaseWriter(
    private val tx: PolicyTransaction,
) {
    fun recordRelease(
        release: TradingPolicyRelease,
        author: String,
        approver: String,
        reason: String,
        approval: PolicyApproval?,
        assignments: List<PolicyAssignment>,
        previousConfiguration: Long?,
        plan: PolicyConfiguration?,
    ) {
        PolicyValidation.validate(release)
        val p = release.version
        val c = release.configurationVersion
        val canonical = PolicyCodec.encodeRelease(release)
        if (plan != null) ensurePolicy(plan.hash == release.configurationHash, "WRONG_CONFIGURATION_HASH")
        if (previousConfiguration != c) {
            tx.write(
                """insert into topology_release(venue_id,c,lineage,topology_hash,parent_c,canonical)
                values (?,?,?,?,?,?)""",
                c,
                tx.lineage,
                release.configurationHash,
                previousConfiguration,
                plan?.canonical,
            )
        }
        tx.write(
            """insert into policy_release
            (venue_id,p,parent_p,c,topology_hash,default_tier_id,canonical,release_hash,author,approver,reason,draft_id,draft_revision)
            values (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            p,
            release.parentVersion.takeIf { approval != null },
            c,
            release.configurationHash,
            release.defaultTierId,
            canonical,
            PolicyCodec.hash(canonical),
            author,
            approver,
            reason,
            approval?.draftId,
            approval?.revision,
        )
        for (asset in release.assets) {
            val id = asset.assetId.value
            tx.write("insert into asset values (?,?,?) on conflict do nothing", id, asset.scale)
            val scale = tx.one("select scale from asset where venue_id=? and asset_id=?", id) { it.getInt(1) }
            ensurePolicy(scale == asset.scale, "ASSET_SCALE_CONFLICT")
            tx.write("insert into asset_rule values (?,?,?,?,?)", p, id, asset.displayName, asset.enabled)
        }
        for (tier in release.tiers) {
            tx.write("insert into tier values (?,?) on conflict do nothing", tier.tierId)
            tx.write("insert into tier_rule values (?,?,?,?,?)", p, tier.tierId, tier.displayName, tier.assignable)
        }
        for (market in release.markets) recordMarket(p, market)
        if (previousConfiguration != null && c != previousConfiguration) {
            tx.write(
                """with prior as (select * from market_assignment where venue_id=? and c=?)
                insert into market_assignment
                select venue_id,?,market_id,ordinal,matching_lineage,ownership_epoch,stream_version from prior""",
                previousConfiguration,
                c,
            )
        }
        tx.batch(
            "insert into market_assignment values (?,?,?,?,?,?,?)",
            assignments.map {
                listOf(
                    c,
                    it.marketId.value,
                    it.ordinal,
                    it.matchingLineage,
                    it.ownershipEpoch,
                    plan?.streams?.getValue(it.marketId) ?: c,
                )
            },
        )
        val ids = tx.many("select market_id from market_assignment where venue_id=? and c=?", c) { it.getString(1) }
        ensurePolicy(ids.toSet() == release.markets.map { it.marketId.value }.toSet(), "MARKET_ASSIGNMENT_MISMATCH")
    }

    private fun recordMarket(
        p: Long,
        rule: PolicyMarket,
    ) {
        val id = rule.marketId.value
        val quote = rule.quoteAssetId.value
        val base = rule.baseAssetId.value
        tx.write("insert into market values (?,?,?,?,?) on conflict do nothing", id, base, quote, rule.executionStep)
        val same =
            tx.one(
                """select 1 from market where venue_id=? and market_id=? and base_asset_id=? and quote_asset_id=? and execution_step=?""",
                id,
                base,
                quote,
                rule.executionStep,
            ) { true }
        ensurePolicy(same == true, "MARKET_IDENTITY_CONFLICT")
        recordSchedule(rule)
        tx.write("insert into tick_table values (?,?,?,?)", p, id, quote)
        tx.batch("insert into tick_band values (?,?,?,?,?)", rule.bands.map { listOf(p, id, it.fromInclusive, it.tick) })
        tx.write("insert into limit_table values (?,?,?,?)", p, id, quote)
        tx.write(
            "insert into market_rule values (?,?,?,?,?,?,?,?,?,?,?)",
            p,
            id,
            rule.status.name,
            rule.marketRevision,
            rule.entryStep,
            rule.marketOrderProtectionBps,
            rule.scheduleId,
            rule.scheduleVersion,
            id,
            id,
        )
        tx.batch(
            "insert into order_limit values (?,?,?,?,?,?,?)",
            rule.limits.map { listOf(p, id, it.orderType.name, it.side.name, it.minimumAmount, it.maximumAmount) },
        )
        tx.batch(
            "insert into allowed_order values (?,?,?,?,?,?)",
            rule.limits.flatMap { limit -> limit.allowed.map { listOf(p, id, limit.orderType.name, limit.side.name, it.name) } },
        )
    }

    private fun recordSchedule(rule: PolicyMarket) {
        val rates =
            rule.rates.toSortedMap().map { (tier, rates) ->
                listOf(rule.scheduleId, rule.scheduleVersion, tier, rates.makerFeeRate.partsPerMillion, rates.takerFeeRate.partsPerMillion)
            }
        val hash = PolicyCodec.hash(rates.joinToString("\n") { it.drop(2).joinToString(":") }.toByteArray())
        val inserted =
            tx.write(
                "insert into fee_schedule(venue_id,schedule_id,version,schedule_hash) values (?,?,?,?) on conflict do nothing",
                rule.scheduleId,
                rule.scheduleVersion,
                hash,
            )
        if (inserted == 1) {
            tx.batch("insert into fee_rate values (?,?,?,?,?,?)", rates)
        } else {
            val recorded =
                tx.one(
                    "select schedule_hash from fee_schedule where venue_id=? and schedule_id=? and version=?",
                    rule.scheduleId,
                    rule.scheduleVersion,
                ) { it.getString(1) }
            ensurePolicy(recorded == hash, "SCHEDULE_VERSION_CONFLICT")
        }
    }
}
