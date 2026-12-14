package com.exchange.core.trading.request.topology

/** 역할이 따를 기대 배치다. 실행할 역할의 자기 선언과 별도로 검증한다. */
class TradingRoleTopology(
    val fundsManifest: TradingClusterManifest,
    assignments: List<TradingMarketAssignment>,
) {
    val assignments: List<TradingMarketAssignment> = java.util.List.copyOf(assignments)

    init {
        require(
            this.assignments
                .map { it.marketId }
                .distinct()
                .size == this.assignments.size,
        ) { "duplicate market assignment" }
        require(this.assignments.map { it.marketId }.toSet() == fundsManifest.markets.map { it.market.marketId }.toSet()) {
            "assignments must cover exactly the registered markets"
        }
        require(this.assignments.all { it.matchingLineage != fundsManifest.lineage }) { "funds and matching lineages must differ" }
    }

    internal fun assignmentsInMarketOrder(): List<TradingMarketAssignment> {
        val byMarket = assignments.associateBy { it.marketId }
        return java.util.List.copyOf(fundsManifest.markets.map { byMarket.getValue(it.market.marketId) })
    }

    internal fun validate(
        declaration: TradingRoleDeclaration,
        expectedRole: TradingServiceRole,
    ) {
        require(declaration.serviceRole == expectedRole) { "ROLE_DECLARATION_MISMATCH" }
        require(declaration.configurationVersion == fundsManifest.configurationVersion) { "role configuration version differs" }
        val owned =
            when (expectedRole) {
                TradingServiceRole.FUNDS -> {
                    require(declaration.lineage == fundsManifest.lineage) { "funds lineage differs" }
                    assignments
                }

                TradingServiceRole.MATCHING -> {
                    assignments.filter { it.matchingLineage == declaration.lineage }
                }

                TradingServiceRole.INTEGRATED -> {
                    throw IllegalArgumentException("integrated composition does not use a split declaration")
                }
            }
        require(owned.isNotEmpty()) { "role must own registered markets" }
        val ids = owned.map { it.marketId }.toSet()
        require(
            declaration.markets
                .map { it.market.marketId }
                .distinct()
                .size == declaration.markets.size,
        ) { "duplicate declared market" }
        require(declaration.markets.map { it.market.marketId }.toSet() == ids) { "declared markets differ from assigned markets" }
        val expectedContexts = fundsManifest.markets.filter { it.market.marketId in ids }.associateBy { it.market.marketId }
        require(declaration.markets.all { expectedContexts[it.market.marketId] == it }) { "declared market or fee policy differs" }
        require(declaration.ownershipEpochs == owned.associate { it.marketId to it.ownershipEpoch }) { "declared ownership epochs differ" }
    }
}
