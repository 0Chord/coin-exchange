package com.exchange.core.trading.policy

import com.exchange.core.common.MarketId
import com.exchange.core.common.UserId
import com.exchange.core.market.OrderValidationBudgetExceededException
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingMarketAssignment
import com.exchange.core.trading.request.topology.TradingRoleTopology

internal class TradingPolicyState(
    private val manifest: TradingClusterManifest,
    private val assignments: List<TradingMarketAssignment>,
) {
    private val lineage = PolicyTopology.lineage(manifest.lineage)
    private val topologyHash = PolicyTopology.configurationHash(manifest, assignments)
    private var pending: PolicyAssembly? = null
    private var last: PolicyDecision? = null
    private var appliedAt = 0L
    private var legacyThrough = 0L
    var active: ActivePolicy? = null
        private set

    fun apply(
        frame: PolicyFrame,
        position: Long,
        lastAdmission: Long,
        successor: TradingRoleTopology?,
        canRetire: (MarketId) -> Boolean,
    ): PolicyReply {
        if (frame.lineage != lineage || frame.changeSeq <= 0 || frame.totalBytes !in 1..PolicyCodec.MAX_CHANGE_BYTES ||
            !id.matches(frame.changeId) || !hash.matches(frame.commandHash) || position <= 0
        ) {
            return PolicyReply("INVALID")
        }
        val previous = last
        if (previous != null && frame.changeSeq == previous.changeSeq) {
            return if (frame.commandHash == previous.commandHash && frame.changeId == previous.changeId) {
                PolicyReply("DECIDED", previous)
            } else {
                PolicyReply("CONFLICT")
            }
        }
        if (frame.changeSeq - 1 != (previous?.changeSeq ?: 0L) || frame.previousHash != previous?.commandHash.orEmpty()) {
            return PolicyReply("SEQUENCE_MISMATCH")
        }
        if (position <= (previous?.logPosition ?: 0L)) return PolicyReply("INVALID_POSITION")
        if (frame.action != PolicyAction.PART && (frame.index != 0 || frame.payload.isNotEmpty())) return PolicyReply("INVALID")
        if (pending == null && frame.action == PolicyAction.BEGIN) pending = PolicyAssembly.begin(frame)
        val assembly = pending ?: return PolicyReply("MISSING_BEGIN")
        if (!assembly.matches(frame)) return PolicyReply("CONFLICT")
        return when (frame.action) {
            PolicyAction.STATUS, PolicyAction.BEGIN -> {
                ready
            }

            PolicyAction.PART -> {
                if (assembly.add(frame)) ready else PolicyReply("INVALID_PART")
            }

            PolicyAction.SEAL -> {
                if (assembly.seal()) ready else PolicyReply("INCOMPLETE")
            }

            PolicyAction.ABORT -> {
                if (assembly.locked) PolicyReply("LOCKED") else decide(frame, PolicyOutcome.ABORTED, position)
            }

            PolicyAction.PROBE_MARKETS, PolicyAction.INSTALL_MARKETS, PolicyAction.COMMIT_MARKETS -> {
                PolicyReply("UNSUPPORTED")
            }

            PolicyAction.COMMIT, PolicyAction.OPEN_MARKETS, PolicyAction.LOCK_MARKETS -> {
                if (!assembly.sealed) return PolicyReply("NOT_SEALED")
                val change = checkNotNull(assembly.command())
                if (change.lineage != lineage) return PolicyReply("CONFLICT")
                if (assembly.locked) return if (frame.action == PolicyAction.LOCK_MARKETS) ready else PolicyReply("LOCKED")
                val expanding = change.addedMarkets.isNotEmpty()
                if (expanding != (frame.action == PolicyAction.LOCK_MARKETS) || expanding != (successor != null)) {
                    return PolicyReply("INVALID_PHASE")
                }
                if (opensMarket(change) != (frame.action == PolicyAction.OPEN_MARKETS)) return PolicyReply("INVALID_PHASE")
                commit(frame, change, position, lastAdmission, successor, canRetire)
            }
        }
    }

    fun sealedChange(frame: PolicyFrame? = null): TradingPolicyChange? {
        val assembly = pending ?: return null
        if (!assembly.sealed || (frame == null && !assembly.locked) || (frame != null && !assembly.matches(frame))) return null
        return assembly.command()
    }

    private fun opensMarket(change: TradingPolicyChange): Boolean {
        val preparing =
            active
                ?.release
                ?.markets
                ?.filter { it.status == PolicyMarketStatus.PREPARING }
                .orEmpty()
        return preparing.isNotEmpty() &&
            change.release?.markets.orEmpty().any { next ->
                next.status == PolicyMarketStatus.OPEN && preparing.any { it.marketId == next.marketId }
            }
    }

    fun expanded(
        frame: PolicyFrame,
        position: Long,
        lastAdmission: Long,
        successor: TradingRoleTopology,
    ): PolicySnapshot {
        val assembly = requireNotNull(pending)
        require(frame.action == PolicyAction.COMMIT_MARKETS && assembly.locked && assembly.matches(frame))
        require(position > (last?.logPosition ?: 0L))
        val change = requireNotNull(assembly.command())
        val next = candidate(change, successor) { true }
        val decision =
            PolicyDecision(
                frame.changeSeq,
                frame.changeId,
                frame.commandHash,
                PolicyOutcome.APPLIED,
                position,
                successor.fundsManifest.configurationVersion,
                next.release.version,
            )
        return PolicySnapshot(
            next.release,
            next.members.values.sortedBy { it.userId.value },
            decision,
            null,
            position,
            if (active == null) lastAdmission else legacyThrough,
        )
    }

    private fun commit(
        frame: PolicyFrame,
        change: TradingPolicyChange,
        position: Long,
        lastAdmission: Long,
        successor: TradingRoleTopology?,
        canRetire: (MarketId) -> Boolean,
    ): PolicyReply {
        if (change.expectedConfigurationVersion != manifest.configurationVersion ||
            change.expectedPolicyVersion != (active?.release?.version ?: 0L)
        ) {
            return decide(frame, PolicyOutcome.REJECTED, position, "STALE_PARENT")
        }
        val next =
            try {
                candidate(change, successor, canRetire)
            } catch (_: OrderValidationBudgetExceededException) {
                return decide(frame, PolicyOutcome.REJECTED, position, "ORDER_VALIDATION_BUDGET_EXCEEDED")
            } catch (_: IllegalArgumentException) {
                return decide(frame, PolicyOutcome.REJECTED, position, "INVALID_POLICY")
            } catch (_: ArithmeticException) {
                return decide(frame, PolicyOutcome.REJECTED, position, "UNREPRESENTABLE")
            }
        if (successor != null) {
            checkNotNull(pending).lock()
            return ready
        }
        if (active == null) legacyThrough = lastAdmission
        active = next
        appliedAt = position
        return decide(frame, PolicyOutcome.APPLIED, position)
    }

    private fun candidate(
        change: TradingPolicyChange,
        successor: TradingRoleTopology?,
        canRetire: (MarketId) -> Boolean,
    ): ActivePolicy {
        require(change.release != null || change.members.isNotEmpty())
        val target = successor?.fundsManifest ?: manifest
        if (successor != null) {
            manifest.requireAppendOnlySuccessor(target)
            require(successor.assignments.containsAll(assignments))
            require(
                PolicyTopology.assignments(target, successor.assignments).drop(manifest.markets.size) ==
                    change.addedMarkets.sortedBy { it.ordinal },
            )
        }
        val previous = active?.release ?: PolicyTopology.seed(manifest, assignments)
        val release = change.release ?: previous
        require(release.configurationVersion == target.configurationVersion)
        require(release.configurationHash == PolicyTopology.configurationHash(target, successor?.assignments ?: assignments))
        if (change.release != null) {
            require(PolicyValidation.revise(previous, release) == release)
            for (market in release.markets) {
                if (market.status == PolicyMarketStatus.RETIRED) require(canRetire(market.marketId))
            }
        }
        val members = HashMap(active?.members.orEmpty())
        for (assignment in change.members) {
            val user = assignment.userId
            require(':' !in user.value && user.value.encodeToByteArray().size <= manifest.limits.maxIdentifierBytes)
            require((members[user]?.revision ?: 0L) == assignment.expectedRevision)
            require(assignment.tierId == null || release.tiers.any { it.tierId == assignment.tierId && it.assignable })
            members[user] = PolicyMember(user, Math.addExact(assignment.expectedRevision, 1L), assignment.tierId)
        }
        return ActivePolicy(release, members, target)
    }

    private fun decide(
        frame: PolicyFrame,
        outcome: PolicyOutcome,
        position: Long,
        reason: String? = null,
    ): PolicyReply {
        val decision =
            PolicyDecision(
                frame.changeSeq,
                frame.changeId,
                frame.commandHash,
                outcome,
                position,
                manifest.configurationVersion,
                active?.release?.version ?: 0L,
                reason,
            )
        pending = null
        last = decision
        return PolicyReply("DECIDED", decision)
    }

    fun snapshot(): PolicySnapshot? {
        if (pending == null && last == null) return null
        val members =
            active
                ?.members
                .orEmpty()
                .values
                .sortedBy { it.userId.value }
        return PolicySnapshot(active?.release, java.util.List.copyOf(members), last, pending?.snapshot(), appliedAt, legacyThrough)
    }

    fun restore(
        saved: PolicySnapshot,
        lastAdmission: Long,
    ) {
        check(last == null && pending == null)
        val copy = PolicyCodec.decodeSnapshot(PolicyCodec.encodeSnapshot(saved))
        val decision = copy.decision
        require(copy.legacyThrough in 0..lastAdmission)
        require((decision?.policyVersion ?: 0L) == (copy.release?.version ?: 0L))
        if (decision != null) {
            require(decision.changeSeq > 0 && decision.logPosition > 0 && decision.configurationVersion == manifest.configurationVersion)
            require(id.matches(decision.changeId) && hash.matches(decision.commandHash))
        }
        if (copy.release == null) {
            require(copy.appliedAt == 0L && copy.members.isEmpty() && copy.legacyThrough == 0L)
            require(decision?.outcome != PolicyOutcome.APPLIED)
        } else {
            require(copy.appliedAt in 1..requireNotNull(decision).logPosition)
            require((decision.outcome == PolicyOutcome.APPLIED) == (copy.appliedAt == decision.logPosition))
            require(copy.release.configurationHash == topologyHash)
            PolicyValidation.validate(copy.release)
            for (member in copy.members) {
                require(member.revision in 1..decision.changeSeq)
                require(
                    ':' !in member.userId.value && member.userId.value
                        .encodeToByteArray()
                        .size <= manifest.limits.maxIdentifierBytes,
                )
            }
            active = ActivePolicy(copy.release, copy.members.associateBy { it.userId }, manifest)
        }
        copy.pending?.let {
            require(it.changeSeq > 0 && it.changeSeq - 1 == (decision?.changeSeq ?: 0L))
            require(it.previousHash == decision?.commandHash.orEmpty() && id.matches(it.changeId) && hash.matches(it.commandHash))
            val prepared = PolicyAssembly(it)
            if (prepared.sealed) {
                val change = requireNotNull(prepared.command())
                require(change.lineage == lineage)
                if (prepared.locked) {
                    require(change.addedMarkets.isNotEmpty() && change.release != null)
                    require(change.expectedConfigurationVersion == manifest.configurationVersion)
                    require(change.expectedPolicyVersion == (copy.release?.version ?: 0L))
                }
            }
            pending = prepared
        }
        last = decision
        appliedAt = copy.appliedAt
        legacyThrough = copy.legacyThrough
    }

    private companion object {
        val id = Regex("[a-zA-Z0-9._-]{1,64}")
        val hash = Regex("[0-9a-f]{64}")
        val ready = PolicyReply("READY")
    }
}
