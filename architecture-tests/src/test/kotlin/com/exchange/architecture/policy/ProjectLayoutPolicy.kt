package com.exchange.architecture.policy

import com.exchange.architecture.support.AllowedFolder
import com.exchange.architecture.support.AllowedSourceRoot
import com.exchange.architecture.support.LayoutPolicy
import com.exchange.architecture.support.ProductionScope
import com.exchange.architecture.support.ScopeProblem
import com.exchange.architecture.support.ScopeProblemCode

/** 운영 코드에 적용하는 이름·배치 정책. 폴더는 명시한 정확한 경로만 허용한다. */
object ProjectLayoutPolicy {
    val target: LayoutPolicy by lazy {
        val root = "src/main/kotlin"
        val generatedRoot = "build/generated/sources/proto/main/java"
        val base = "com/exchange/core"

        fun trading(
            path: String,
            reason: String,
        ) = AllowedFolder("domain-trading-${path.replace('/', '-')}", "domain-trading", root, "$base/trading/$path", reason)

        LayoutPolicy(
            ProductionScope.requiredTypes.keys
                .sorted()
                .map { AllowedSourceRoot(it, root) } +
                AllowedSourceRoot("app-trading-protocol", generatedRoot, ":app-trading-protocol:generateProto"),
            ApplicationLayoutPolicy.folders +
                listOf(
                    AllowedFolder(
                        "admission-generated-codec",
                        "app-trading-protocol",
                        generatedRoot,
                        "$base/api/trading/infrastructure/codec/generated",
                        "접수 Protobuf 스키마가 생성한 Java 변환 코드",
                    ),
                    AllowedFolder("ledger-balance", "domain-ledger", root, "$base/ledger/balance", "자산별 잔고 전이"),
                    AllowedFolder("ledger-account", "domain-ledger", root, "$base/ledger/account", "원장 계정 식별자"),
                    AllowedFolder("ledger-transaction", "domain-ledger", root, "$base/ledger/transaction", "분개와 자산별 균형"),
                    AllowedFolder("ledger-opening", "domain-ledger", root, "$base/ledger/opening", "최초 자금 지급"),
                    AllowedFolder("ledger-reconciliation", "domain-ledger", root, "$base/ledger/reconciliation", "잔고 복원과 원장 대사"),
                    AllowedFolder("market-data-book", "domain-market-data", root, "$base/marketdata/book", "공개 호가의 가격별 잔량"),
                    AllowedFolder("market-data-candle", "domain-market-data", root, "$base/marketdata/candle", "정산 체결의 봉 집계"),
                    AllowedFolder("order-market", "domain-order", root, "$base/order/market", "시장가 주문 수수료 계산"),
                    AllowedFolder("order-reservation", "domain-order", root, "$base/order/reservation", "주문별 자금 예약과 반환"),
                    AllowedFolder("order-settlement", "domain-order", root, "$base/order/settlement", "체결 정산 계산과 결과"),
                    AllowedFolder("matching-command", "domain-matching", root, "$base/matching/command", "매칭 입력과 주문 규칙"),
                    AllowedFolder("matching-event", "domain-matching", root, "$base/matching/event", "매칭 결과 이벤트"),
                    AllowedFolder("matching-book", "domain-matching", root, "$base/matching/book", "가격과 주문 순서를 유지하는 내부 주문장"),
                    AllowedFolder("matching-result", "domain-matching", root, "$base/matching/result", "매칭 결과 검증과 이력"),
                    AllowedFolder("matching-engine", "domain-matching", root, "$base/matching/engine", "매칭 계획과 주문장 상태 전이"),
                    AllowedFolder("matching-processor", "domain-matching", root, "$base/matching/processor", "마켓별 단일 스레드 실행기"),
                    trading("request", "주문과 취소 요청, 응답과 식별자"),
                    trading("request/inbox", "요청 중복 검사와 응답 확인, 채널 관리"),
                    trading("request/topology", "클러스터 역할과 마켓 배치"),
                    trading("request/execution", "실행 단계와 응답, 상태 위반"),
                    trading("encoding", "예약과 체결 식별자 및 복구 원장의 해시 인코딩"),
                    trading("admission", "주문 접수와 예약 계산"),
                    trading("settlement", "매칭 체결 변환과 원장 거래 식별자 생성"),
                    trading("history", "거래 이력 값과 저장 계약"),
                    trading("history/query", "조회용 기록의 보존과 회수"),
                    trading("history/checkpoint", "거래 복원 데이터와 원본 대조"),
                    trading("protocol", "매칭 입력과 결과의 수신 조건 및 검증"),
                    trading("protocol/capacity", "자금과 매칭이 공유하는 주문 메시지와 스냅샷의 크기 검사"),
                    trading("protocol/dispatch", "자금에서 매칭으로 전달하는 주문과 확인 응답"),
                    trading("protocol/result", "매칭에서 자금으로 전달하는 결과와 정산 확인 응답"),
                    trading("funding", "주문 접수와 취소, 정산 결과 적용"),
                    trading("funding/state", "잔고와 활성 주문, 결과 적용 순번"),
                    trading("funding/dispatch", "주문 전달 대기열과 확인된 주문 회수"),
                    trading("funding/ledger", "자금 원장 보관과 진행 순번"),
                    trading("funding/recovery", "자금 상태 복원과 정합성 검증"),
                    trading("policy", "거래 조건의 버전 관리와 접수 시점 정책 확정"),
                    trading("matching", "예약 주문 매칭과 결과 보관"),
                    trading("runtime", "통합 거래 실행과 역할 조립"),
                ) +
                listOf("common", "fee", "market", "order", "settlement").map {
                    AllowedFolder("domain-$it", "domain-$it", root, "$base/$it", "기술 독립 코어")
                },
            PortPlacementPolicy.common.copy(
                storeTargets =
                    mapOf(
                        "order-ports" to "order-persistence",
                        "ledger-ports" to "ledger-persistence",
                        "domain-trading-history" to "trading-history",
                        "matching-ports" to "matching-persistence",
                        "market-ports" to "market-persistence",
                        "trading-ports" to "trading-persistence",
                        "ledger-stream-ports" to "trading-persistence",
                    ),
            ),
        )
    }
}

/** 경로 문자열을 관대하게 보정하면 정책의 오타가 새 허용 범위로 바뀔 수 있어 거절한다. */
object LayoutPolicyValidation {
    fun relativePath(value: String): Boolean =
        value.isNotBlank() && !value.startsWith('/') &&
            !value.contains('\\') && value.split('/').all { it.isNotBlank() && it != "." && it != ".." && '*' !in it }

    fun inspect(
        policy: LayoutPolicy,
        modules: Set<String>,
    ): List<ScopeProblem> {
        val errors = mutableListOf<ScopeProblem>()

        fun invalid(
            subject: String,
            detail: String,
        ) {
            errors += ScopeProblem(ScopeProblemCode.INVALID_TARGET_INPUT, subject, detail)
        }
        if (policy.roots.isEmpty() || policy.folders.isEmpty()) invalid("layout-policy", "허용 루트·폴더가 비어 있습니다")
        policy.roots
            .groupBy { it.module to it.path }
            .filterValues { it.size != 1 }
            .keys
            .forEach { invalid(it.toString(), "루트 중복") }
        policy.roots.forEach {
            if (it.module !in modules || !relativePath(it.path) ||
                it.producer?.isBlank() == true
            ) {
                invalid(it.toString(), "모듈·루트·생산 작업을 확인하세요")
            }
        }
        policy.folders
            .groupBy { it.id }
            .filterValues { it.size != 1 }
            .keys
            .forEach { invalid(it, "위치 식별자 중복") }
        policy.folders
            .groupBy {
                Triple(it.module, it.sourceRoot, it.folder)
            }.filterValues { it.size != 1 }
            .keys
            .forEach { invalid(it.toString(), "폴더 중복") }
        policy.folders.forEach {
            if (it.id.isBlank() || it.module !in modules || !relativePath(it.sourceRoot) || !relativePath(it.folder) ||
                it.reason.isBlank() ||
                policy.roots.none { root -> root.module == it.module && root.path == it.sourceRoot }
            ) {
                invalid(it.id, "유효한 모듈·루트·폴더·이유가 필요합니다")
            }
        }
        return errors
    }
}
