package com.exchange.core.api.trading.infrastructure.aeron.settings

import com.exchange.core.trading.request.topology.ClusterLineage
import com.exchange.core.trading.request.topology.TradingClusterManifest
import com.exchange.core.trading.request.topology.TradingServiceRole

/** 구버전의 단일 매칭 설정과 담당자별 설정을 함께 지정할 수 없다. */
internal class SplitMatchingOwners(
    private val environment: Map<String, String>,
) {
    fun read(
        manifest: TradingClusterManifest,
        historical: Boolean = false,
    ): List<SplitConfiguredMatchingOwner> {
        val legacyNames =
            setOf("SPLIT_MATCHING_LINEAGE_HIGH", "SPLIT_MATCHING_LINEAGE_LOW", "SPLIT_OWNERSHIP_EPOCH", "SPLIT_MATCHING_INGRESS")
        val indexedName = Regex("SPLIT_MATCHING_([0-9]+)_.*")
        val count = environment["SPLIT_MATCHING_OWNER_COUNT"]?.toInt()
        if (count == null) {
            require(environment.keys.none { indexedName.matches(it) || it.startsWith("SPLIT_SELF_MATCHING_") }) {
                "담당별 설정은 SPLIT_MATCHING_OWNER_COUNT와 함께 공급해야 합니다"
            }
            return listOf(
                SplitConfiguredMatchingOwner(
                    ClusterLineage(required("SPLIT_MATCHING_LINEAGE_HIGH").toLong(), required("SPLIT_MATCHING_LINEAGE_LOW").toLong()),
                    required("SPLIT_OWNERSHIP_EPOCH").toLong(),
                    manifest.markets,
                ),
            )
        }
        require(count in 1..2) { "매칭 담당은 1~2개만 지원합니다" }
        require(environment.keys.none { it in legacyNames }) { "기존 단일 담당 설정과 담당별 설정을 함께 공급할 수 없습니다" }
        require(
            environment.keys
                .mapNotNull {
                    indexedName
                        .matchEntire(it)
                        ?.groupValues
                        ?.get(1)
                        ?.toInt()
                }.all { it in 0 until count },
        ) { "선언한 담당 수 밖의 설정입니다" }
        return (0 until count).map { index ->
            val prefix = "SPLIT_MATCHING_${index}_"
            val lineage = ClusterLineage(required("${prefix}LINEAGE_HIGH").toLong(), required("${prefix}LINEAGE_LOW").toLong())
            val ids = required("${prefix}MARKETS").split(',').map(String::trim)
            require(ids.isNotEmpty() && ids.all(String::isNotBlank) && ids.distinct().size == ids.size) { "담당 마켓 목록이 비었거나 중복됐습니다" }
            val assigned = manifest.markets.filter { it.market.marketId.value in ids }
            require(assigned.isNotEmpty() && (historical || assigned.size == ids.size)) { "등록되지 않은 담당 마켓입니다" }
            SplitConfiguredMatchingOwner(
                lineage,
                required("${prefix}OWNERSHIP_EPOCH").toLong(),
                assigned,
                SplitMatchingTarget(lineage, required("${prefix}CLUSTER_ID").toInt(), required("${prefix}INGRESS")),
            )
        }
    }

    fun selectedLineage(owners: List<SplitConfiguredMatchingOwner>): ClusterLineage =
        if (environment["SPLIT_MATCHING_OWNER_COUNT"] != null && environment["SPLIT_ROLE"] == TradingServiceRole.MATCHING.name) {
            ClusterLineage(
                required("SPLIT_SELF_MATCHING_LINEAGE_HIGH").toLong(),
                required("SPLIT_SELF_MATCHING_LINEAGE_LOW").toLong(),
            )
        } else {
            owners.minWith(compareBy({ it.lineage.high }, { it.lineage.low })).lineage
        }

    private fun required(name: String): String = requireNotNull(environment[name]) { "$name 설정이 필요합니다" }
}
