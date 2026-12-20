package com.exchange.architecture.support

import java.io.File
import java.nio.file.Path

/**
 * 운영 코드의 수집·역할 기준. 이 목록은 실제 Gradle 모듈을 발견하는 근거로 사용하지 않는다.
 * 새 모듈의 등록 누락을 잡으려면 발견 목록을 별도로 받아야 한다.
 */
object ProductionScope {
    // 어노테이션을 없애거나 저장 기술을 바꿔도 영속 모델의 포트 노출을 계속 검사한다.
    val persistenceTypes = setOf("com.exchange.core.api.matching.infrastructure.persistence.MatchingEventEntity")

    val requiredTypes =
        mapOf(
            "domain-common" to setOf("com.exchange.core.common.Amount"),
            "domain-fee" to setOf("com.exchange.core.fee.TradingFeeCalculator"),
            "domain-market" to setOf("com.exchange.core.market.MarketDefinition"),
            "domain-market-data" to setOf("com.exchange.core.marketdata.candle.CandleInterval"),
            "domain-settlement" to setOf("com.exchange.core.settlement.OrderSettlementCalculator"),
            "domain-order" to setOf("com.exchange.core.order.reservation.OrderReservation"),
            "domain-ledger" to setOf("com.exchange.core.ledger.balance.Balance"),
            "domain-matching" to setOf("com.exchange.core.matching.engine.MatchingEngine"),
            "domain-trading" to setOf("com.exchange.core.trading.admission.OrderAdmissionCalculator"),
            "app-trading-protocol" to setOf("com.exchange.core.api.trading.infrastructure.codec.bounded.BoundedTradingCodec"),
            "app-trading-history" to setOf("com.exchange.core.api.trading.infrastructure.history.RocksDbTradingHistoryStore"),
            "app-ledger" to setOf("com.exchange.core.api.ledger.application.PrepareDevelopmentBalanceUseCase"),
            "app-ledger-stream" to setOf("com.exchange.core.api.ledger.stream.application.port.FundsLedgerPublisher"),
            "app-market" to setOf("com.exchange.core.api.market.application.MarketConfigurationUseCase"),
            "app-market-data" to setOf("com.exchange.core.api.marketdata.application.PublicMarketDataUseCase"),
            "app-matching" to setOf("com.exchange.core.api.matching.application.MatchingCoordinator"),
            "app-order" to setOf("com.exchange.core.api.order.application.SubmitOrderUseCase"),
            "app-trading-engine" to setOf("com.exchange.core.api.trading.infrastructure.aeron.cluster.SplitTradingClusterAdapter"),
            "app-trading-feed" to setOf("com.exchange.core.api.trading.infrastructure.aeron.feed.archive.ArchiveOrderQueryFeedWorker"),
            "app-trading-gateway" to setOf("com.exchange.core.api.trading.infrastructure.aeron.gateway.bounded.BoundedAeronGateway"),
            "app-trading-projection" to setOf("com.exchange.core.api.trading.infrastructure.persistence.PostgresOrderQueryFeedStore"),
            "app-trading-query" to setOf("com.exchange.core.api.trading.application.OrderQueryUseCase"),
            "app-trading-recovery" to setOf("com.exchange.core.api.trading.infrastructure.recovery.gate.SplitRecoveryAuthority"),
            "app-api" to setOf("com.exchange.core.ExchangeCoreApplication"),
        )
    val roles =
        RoleRegistration(
            domainModules = requiredTypes.keys.filterTo(mutableSetOf()) { it.startsWith("domain-") },
            externalPorts =
                setOf(
                    "com.exchange.core.api.order.application.port.OrderReservationStore",
                    "com.exchange.core.api.ledger.application.port.BalanceStore",
                    "com.exchange.core.api.ledger.application.port.DevelopmentBalanceStore",
                    "com.exchange.core.api.ledger.application.port.LedgerTransactionStore",
                    "com.exchange.core.api.ledger.application.port.LedgerReconciliationStore",
                    "com.exchange.core.trading.history.TradingHistoryStore",
                    "com.exchange.core.api.matching.application.port.MatchingEventStore",
                    "com.exchange.core.api.matching.application.port.MatchingEventPublisher",
                    "com.exchange.core.api.market.application.port.MarketConfigurationStore",
                    "com.exchange.core.api.trading.application.port.OrderQueryStore",
                    "com.exchange.core.api.ledger.stream.application.port.FundsLedgerIngestionStore",
                    "com.exchange.core.api.ledger.stream.application.port.FundsLedgerPublisher",
                ),
            executors =
                setOf(
                    "com.exchange.core.matching.processor.MarketCommandProcessor",
                    "com.exchange.core.matching.processor.InMemoryMarketCommandProcessor",
                    "com.exchange.core.matching.processor.MarketWorker",
                    // 상태 소유자는 이력 저장 확인·cold 조회를 조율한다. 계산기는 순수 역할을 유지한다.
                    "com.exchange.core.trading.runtime.AdmissionBook",
                    "com.exchange.core.trading.runtime.AdmissionHistory",
                    "com.exchange.core.trading.runtime.AdmissionCheckpoint",
                ),
            reviewedPureInterfaces =
                setOf(
                    "com.exchange.core.market.ListedMarket",
                    "com.exchange.core.matching.command.MatchingCommand",
                    "com.exchange.core.matching.event.MatchingEvent",
                    "com.exchange.core.trading.history.checkpoint.LiveOrderView",
                    "com.exchange.core.settlement.SettlementBalanceLookup",
                    // 도메인은 시계나 계측 라이브러리 없이 실행 단계만 알린다.
                    "com.exchange.core.trading.runtime.TradingExecutionObserver",
                    // 자금 상태는 기록 장치에 의존하지 않고 적용한 금융 효과만 알린다.
                    "com.exchange.core.trading.funding.state.FundsArchiveFacts",
                ),
        )

    fun inventory() =
        GradleModuleInventory(
            discoveredModules = csv("architecture.discoveredJvmProjects"),
            productionModules = csv("architecture.registration.production"),
            nonProductionModules = csv("architecture.registration.nonProduction"),
        )

    fun nonProductionTargets() =
        IsolationInputs.targets(
            System.getProperty("architecture.sourceInventory"),
            System.getProperty("architecture.sourceOutputs"),
            inventory(),
        )

    fun outputs(): List<ModuleOutput> =
        System
            .getProperties()
            .stringPropertyNames()
            .filter { it.startsWith("architecture.outputs.") }
            .sorted()
            .map {
                ModuleOutput(it.removePrefix("architecture.outputs."), paths(it))
            }

    fun expectations() =
        ScopeExpectations(
            requiredTypesByModule = requiredTypes,
            requiredRoles = mapOf("ports" to roles.externalPorts, "executors" to roles.executors),
            forbiddenRoots = paths("architecture.forbiddenOutputs").toSet(),
            projectPackagePrefixes = setOf("com.exchange.core.", "com.exchange.architecture."),
            forbiddenTypePrefixes = setOf("com.exchange.architecture."),
        )

    private fun csv(property: String) = required(property).split(',').filter { it.isNotBlank() }.toSet()

    private fun paths(property: String) = required(property).split(File.pathSeparator).filter { it.isNotBlank() }.map(Path::of)

    private fun required(property: String) = requireNotNull(System.getProperty(property)) { "Gradle must provide $property" }
}
