package com.exchange.architecture.support

import com.exchange.architecture.rules.NamingRules
import com.tngtech.archunit.core.domain.JavaClass

/**
 * 전체 운영 수집 결과를 기존 HTTP·application 검사 입력으로 연결한다.
 * 클래스별 등록표 대신 패키지·어노테이션·현재 포트 계약을 사용한다. 업무 이름의 의미는 판정하지 않는다.
 */
object ProductionBoundaryInputs {
    private const val BASE = "com.exchange.core"
    private const val ORDER_APPLICATION = "$BASE.api.order.application"
    private const val LEDGER_APPLICATION = "$BASE.api.ledger.application"
    private const val MARKET_APPLICATION = "$BASE.api.market.application"
    private const val TRADING_APPLICATION = "$BASE.api.trading.application"
    private const val MARKETDATA_APPLICATION = "$BASE.api.marketdata.application"
    private val useCasePackages =
        setOf(ORDER_APPLICATION, LEDGER_APPLICATION, MARKET_APPLICATION, TRADING_APPLICATION, MARKETDATA_APPLICATION)
    private val applicationPackages = useCasePackages + setOf("$BASE.api.matching.application", "$BASE.api.ledger.stream.application")
    private val apiPackages =
        setOf("$BASE.api.order.api", "$BASE.api.market.api", "$BASE.api.marketdata.api", "$BASE.api.trading.api", "$BASE.api.common")
    private const val CONFIGURATION_PACKAGE = "$BASE.api.config"
    private const val EXECUTOR_CONTRACT = "$BASE.matching.processor.MarketCommandProcessor"

    // ARCH-01은 두 상태의 기술 의존을 검사하고, ARCH-04는 유즈케이스가 실행 상태를 직접 참조하지 못하게 한다.
    private val tradingStateOwners = setOf("$BASE.trading.runtime.TradingState", "$BASE.trading.runtime.OrderAdmissionState")
    private val executorImplementations = (ProductionScope.roles.executors - EXECUTOR_CONTRACT) + tradingStateOwners
    private val httpContracts =
        setOf(
            "$BASE.marketdata.book.PublicOrderBookLevel",
            "$BASE.matching.command.MatchingCommand",
            "$BASE.matching.event.MatchingEvent",
            "$BASE.order.OrderAdmissionInput",
            "$BASE.trading.request.topology.ClusterLineage",
            "$BASE.trading.protocol.result.MatchingResultStream",
        )
    private val httpEnums =
        setOf(
            "$BASE.marketdata.candle.CandleInterval",
            "$BASE.order.Side",
            "$BASE.order.OrderType",
            "$BASE.order.TimeInForce",
            "$BASE.trading.protocol.result.MatchingResultDirection",
            "$BASE.matching.event.MarketOrderTerminationReason",
        )

    // HTTP가 변환하는 공개 입력·결과만 DATA로 분류한다.
    private val applicationHttpData =
        setOf("Registration", "Release", "Summary", "Error", "Exception", "ActivationStatus", "Stage")
            .map { "$MARKET_APPLICATION.model.MarketConfiguration$it" }
            .toSet() +
            setOf(
                "$MARKET_APPLICATION.model.MemberTradingTerms",
                "$MARKET_APPLICATION.model.PolicyApproval",
                "$MARKET_APPLICATION.model.PolicyCommandKey",
                "$MARKET_APPLICATION.model.PolicyConflict",
                "$MARKET_APPLICATION.model.PolicyDraft",
                "$MARKET_APPLICATION.model.PolicyOperator",
                "$MARKET_APPLICATION.model.PolicyStatus",
                "$MARKET_APPLICATION.model.PolicyTemplate",
                "$MARKET_APPLICATION.model.PolicyUnavailable",
                "$MARKETDATA_APPLICATION.model.PublicMarketRules",
                "$ORDER_APPLICATION.model.TradingAdmissionResult",
                "$ORDER_APPLICATION.model.TradingOrderSubmission",
                "$ORDER_APPLICATION.model.BoundedTradingResult",
                "$ORDER_APPLICATION.model.BoundedTradingOrderSubmission",
                "$ORDER_APPLICATION.model.BoundedTradingCancellation",
                "$TRADING_APPLICATION.model.OrderQueryCode",
                "$TRADING_APPLICATION.model.order.OrderQueryResult",
                "$TRADING_APPLICATION.model.order.OrderListQueryResult",
                "$TRADING_APPLICATION.model.balance.BalanceQueryCode",
                "$TRADING_APPLICATION.model.balance.BalanceQueryResult",
                "$TRADING_APPLICATION.model.order.OrderQueryRecord",
                "$TRADING_APPLICATION.model.OrderQueryProgress",
                "$TRADING_APPLICATION.model.OrderQueryLifecycle",
                "$TRADING_APPLICATION.model.OrderQueryFreshness",
                "$TRADING_APPLICATION.model.order.OrderQueryFinancialStatus",
                "$TRADING_APPLICATION.model.order.OrderQueryPendingReason",
                "$TRADING_APPLICATION.model.order.OrderQueryOrderState",
                "$TRADING_APPLICATION.model.fill.OrderFillQueryResult",
                "$TRADING_APPLICATION.model.market.LatestSettledTradeQueryResult",
                "$TRADING_APPLICATION.model.market.LatestSettledTrade",
                "$TRADING_APPLICATION.model.market.Candle",
                "$TRADING_APPLICATION.model.market.CandleQueryResult",
                "$TRADING_APPLICATION.model.market.CandleQueryWindow",
                "$MARKETDATA_APPLICATION.model.PublicMarketCatalogRead",
                "$MARKETDATA_APPLICATION.model.PublicMarketCatalog",
                "$MARKETDATA_APPLICATION.model.PublicMarket",
                "$MARKETDATA_APPLICATION.model.PublicMarketAccess",
                "$TRADING_APPLICATION.model.market.PublicOrderBookQueryResult",
                "$TRADING_APPLICATION.model.fill.OrderFill",
                "$TRADING_APPLICATION.model.fill.OrderFillCursor",
                "$TRADING_APPLICATION.model.fill.OrderFillRole",
                "$TRADING_APPLICATION.model.fill.OrderFillSettlementStatus",
                "$TRADING_APPLICATION.model.fill.OrderChargedFee",
            )

    private const val MARKET_DATA_SOCKET = "$BASE.api.marketdata.api.websocket.MarketDataWebSocketHandler"

    // 현재 공개 진입점의 삭제를 잡는 최소 기대이며, 전체 검사 대상의 등록표가 아니다.
    private val requiredByModule =
        mapOf(
            "app-api" to
                setOf(
                    "$BASE.api.trading.api.query.OrderQueryController",
                    "$BASE.api.trading.api.query.BalanceQueryController",
                    "$BASE.api.marketdata.api.PublicMarketDataController",
                    MARKET_DATA_SOCKET,
                    "$BASE.api.trading.api.BoundedTradingOrderController",
                    "$BASE.api.market.api.MarketConfigurationController",
                ),
            "app-ledger" to
                setOf(
                    "$LEDGER_APPLICATION.PrepareDevelopmentBalanceUseCase",
                    "$LEDGER_APPLICATION.ReconcileLedgerUseCase",
                ),
            "app-market" to
                setOf(
                    "$MARKET_APPLICATION.MarketConfigurationUseCase",
                    "$MARKET_APPLICATION.MemberTermsUseCase",
                    "$MARKET_APPLICATION.PolicyAdminUseCase",
                ),
            "app-market-data" to
                setOf(
                    "$MARKETDATA_APPLICATION.PublicMarketDataUseCase",
                ),
            "app-matching" to
                setOf(
                    "$BASE.api.matching.application.MatchingCoordinator",
                ),
            "app-order" to
                setOf(
                    "$ORDER_APPLICATION.SubmitTradingOrderUseCase",
                    "$ORDER_APPLICATION.SubmitOrderUseCase",
                    "$ORDER_APPLICATION.CancelOrderUseCase",
                    "$ORDER_APPLICATION.BoundedTradingOrderUseCase",
                ),
            "app-trading-query" to
                setOf(
                    "$TRADING_APPLICATION.OrderQueryUseCase",
                    "$TRADING_APPLICATION.BalanceQueryUseCase",
                    "$TRADING_APPLICATION.CandleQueryUseCase",
                ),
        )
    val requiredTypes = requiredByModule.values.flatten().toSet()

    fun expectations() =
        ProductionScope.expectations().let { scope ->
            scope.copy(
                requiredTypesByModule =
                    scope.requiredTypesByModule.mapValues { (module, anchors) ->
                        anchors + requiredByModule[module].orEmpty() +
                            if (module == "domain-trading") tradingStateOwners else emptySet()
                    },
            )
        }

    fun http(scope: ScopeImportResult) = HttpRoleRegistration(select(scope), apiPackages, setOf(BASE))

    fun application(scope: ScopeImportResult): ApplicationRoleRegistration {
        val modules = scope.classesByModule.flatMap { (module, classes) -> classes.map { it.name to module } }.toMap()
        val groups = mutableMapOf<ApplicationRole, MutableSet<String>>()
        select(scope).forEach { (role, names) ->
            names.forEach { name ->
                val applicationRole =
                    when (role) {
                        HttpRole.CONTROLLER, HttpRole.CONVERSION -> {
                            ApplicationRole.HTTP
                        }

                        HttpRole.USE_CASE -> {
                            ApplicationRole.APPLICATION
                        }

                        HttpRole.DATA -> {
                            // HTTP 공개 결과도 application 내부의 기술·구현 참조 검사를 계속 받는다.
                            if (applicationPackages.any { inPackage(name, it) }) ApplicationRole.APPLICATION else ApplicationRole.DOMAIN
                        }

                        HttpRole.PORT -> {
                            ApplicationRole.PORT
                        }

                        HttpRole.ENTITY -> {
                            ApplicationRole.ENTITY
                        }

                        HttpRole.INFRASTRUCTURE -> {
                            ApplicationRole.INFRASTRUCTURE
                        }

                        HttpRole.CONFIGURATION -> {
                            ApplicationRole.CONFIGURATION
                        }

                        HttpRole.COLLABORATOR -> {
                            when {
                                applicationPackages.any { inPackage(name, it) } -> ApplicationRole.APPLICATION
                                name == EXECUTOR_CONTRACT -> ApplicationRole.EXECUTOR
                                modules[name] in ProductionScope.roles.domainModules -> ApplicationRole.DOMAIN
                                else -> ApplicationRole.INFRASTRUCTURE
                            }
                        }
                    }
                groups.getOrPut(applicationRole) { linkedSetOf() }.add(name)
            }
        }
        return ApplicationRoleRegistration(groups, applicationPackages, setOf(CONFIGURATION_PACKAGE), setOf(BASE))
    }

    private fun select(scope: ScopeImportResult): Map<HttpRole, Set<String>> {
        val groups = mutableMapOf<HttpRole, MutableSet<String>>()
        scope.classesByModule.forEach { (module, classes) ->
            val classesByName = classes.associateBy { it.name }
            classes.forEach { type ->
                // 중첩·합성 타입은 기존 검사기가 실제 포함 관계로 따라간다. 독립 역할 단서가 있으면 함께 남긴다.
                val explicit = explicitRoles(type)
                val business = applicationPackages.any { inPackage(type.name, it) }
                val selected = explicit.toMutableSet()
                if (!type.enclosingClass.isPresent && (selected.isEmpty() || (business && !type.isInterface))) {
                    selected +=
                        when {
                            type.name in applicationHttpData -> {
                                HttpRole.DATA
                            }

                            business -> {
                                if (type.packageName in useCasePackages &&
                                    NamingRules.isUseCaseEntry(type, classesByName["${type.name}Impl"])
                                ) {
                                    HttpRole.USE_CASE
                                } else {
                                    HttpRole.COLLABORATOR
                                }
                            }

                            apiPackages.any { inPackage(type.name, it) } -> {
                                HttpRole.CONVERSION
                            }

                            inPackage(type.name, CONFIGURATION_PACKAGE) -> {
                                HttpRole.CONFIGURATION
                            }

                            module in ProductionScope.roles.domainModules -> {
                                if (httpData(type, module)) HttpRole.DATA else HttpRole.COLLABORATOR
                            }

                            else -> {
                                HttpRole.INFRASTRUCTURE
                            }
                        }
                }
                selected.forEach { groups.getOrPut(it) { linkedSetOf() }.add(type.name) }
            }
        }
        // 자동 선택과 별도로 핵심 타입의 존재를 확인하므로 삭제를 빈 검사 통과로 바꾸지 않는다.
        groups.getOrPut(HttpRole.CONTROLLER) { linkedSetOf() }.addAll(
            requiredTypes.filter {
                it.endsWith("Controller") ||
                    it == MARKET_DATA_SOCKET
            },
        )
        groups.getOrPut(HttpRole.USE_CASE) { linkedSetOf() }.addAll(requiredTypes.filter { it.endsWith("UseCase") })
        groups.getOrPut(HttpRole.COLLABORATOR) { linkedSetOf() }.add("$BASE.api.matching.application.MatchingCoordinator")
        return groups
    }

    private fun explicitRoles(type: JavaClass): Set<HttpRole> =
        buildSet {
            if (type.name in ProductionScope.roles.externalPorts) add(HttpRole.PORT)
            if (!type.isAnnotation && (type.name == MARKET_DATA_SOCKET || tagged(type, "org.springframework.stereotype.Controller"))) {
                add(HttpRole.CONTROLLER)
            }
            if (!type.isAnnotation && tagged(type, "org.springframework.context.annotation.Configuration")) add(HttpRole.CONFIGURATION)
            if (type.isAnnotatedWith("jakarta.persistence.Entity")) add(HttpRole.ENTITY)
            val implementation = !type.isInterface && type.allRawInterfaces.any { it.name in ProductionScope.roles.externalPorts }
            val executorImplementation = type.name in executorImplementations
            val technologyFolder = listOf(".persistence", ".publish", ".infrastructure").any { type.packageName.contains(it) }
            if (implementation || executorImplementation || (
                    technologyFolder && !type.enclosingClass.isPresent &&
                        type.name !in ProductionScope.roles.externalPorts && HttpRole.ENTITY !in this
                )
            ) {
                add(HttpRole.INFRASTRUCTURE)
            }
        }

    private fun httpData(
        type: JavaClass,
        module: String,
    ): Boolean =
        module == "domain-common" ||
            type.name in httpContracts || type.allRawInterfaces.any { it.name in httpContracts } ||
            type.name in httpEnums || type.isAssignableTo("java.lang.Throwable")

    private fun tagged(
        type: JavaClass,
        annotation: String,
    ) = type.isAnnotatedWith(annotation) || type.isMetaAnnotatedWith(annotation)

    private fun inPackage(
        name: String,
        pkg: String,
    ) = name.startsWith("$pkg.")
}
