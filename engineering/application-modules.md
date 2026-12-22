# 주문 한 건으로 읽는 애플리케이션 모듈

거래 규칙과 상태는 9개 `domain-*` 모듈에 둡니다. 순수 Kotlin으로 작성한 도메인 코드는 Spring, Aeron, 데이터베이스 드라이버를 참조하지 않습니다.
15개 `app-*` 모듈은 업무별 진입점과 외부 연결 방식을 나눕니다. 실행할 프로세스 수는 [실행 구성](exchange-architecture-lld.md#실행-단위와-모듈)에서 정합니다.

[주문과 조회](#주문을-접수하고-체결-내역을-읽는-순서)  /  [도메인 9개](#도메인에서-결정하는-것)  /  [앱 15개](#모듈별-책임)  /  [Gradle 직접 의존성](#gradle-직접-의존성)  /  [계산과 반영](#계산과-반영의-경계)

## 주문을 접수하고 체결 내역을 읽는 순서

아래 화살표는 **실행 중 요청과 데이터가 이동하는 방향**입니다. v3 주문 API에 자금과 매칭을 분리한 클러스터를 연결하고, 두 역할의 확정 로그를 Archive에서 읽는 구성입니다. 주문을 받아들인 자금 엔진은 접수 결과를 돌려주고 매칭 엔진에 주문을 전달합니다. 이 두 작업은 독립적입니다. HTTP 202만으로는 체결 여부나 정산 완료를 알 수 없습니다.

[![주문 접수와 자금 예약, 매칭 결과 정산, Archive 재생을 통한 거래 조회와 공개 시세 제공](../.github/assets/trading-module-flow.svg)](../.github/assets/trading-module-flow.svg)

1. **접수할 때** [`BoundedTradingOrderController`](../app-api/src/main/kotlin/com/exchange/core/api/trading/api/BoundedTradingOrderController.kt)가 요청을 변환합니다. [`BoundedTradingOrderUseCaseImpl`](../app-order/src/main/kotlin/com/exchange/core/api/order/application/BoundedTradingOrderUseCaseImpl.kt)은 준비 중인 마켓에 새 주문을 보내지 않습니다. 취소는 기존 주문의 예약금을 돌려줄 수 있도록 게이트웨이에 전달합니다.
2. **요청을 보낼 때** `app-order`가 정의한 [`BoundedTradingOrderGateway`](../app-order/src/main/kotlin/com/exchange/core/api/order/application/port/BoundedTradingOrderGateway.kt)를 `app-trading-gateway`의 [`BoundedAeronGateway`](../app-trading-gateway/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/gateway/bounded/BoundedAeronGateway.kt)가 구현합니다. [`BoundedTradingGatewayConfig`](../app-api/src/main/kotlin/com/exchange/core/api/config/BoundedTradingGatewayConfig.kt)에서 둘을 연결합니다. 주문 코드는 Aeron 세션을 다루지 않습니다.
3. 클러스터가 **명령을 확정**하면 [`SplitTradingClusterAdapter`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitTradingClusterAdapter.kt)가 자금 또는 매칭 역할에 맞게 적용합니다. 자금 엔진이 잔고를 예약하고, [`FundsOrderDeliveryAgent`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/orders/FundsOrderDeliveryAgent.kt)가 매칭 엔진에 예약된 주문을 전달합니다. [`MatchingResultDeliveryAgent`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/results/MatchingResultDeliveryAgent.kt)는 결과를 자금 엔진으로 보내 정산을 이어갑니다. 접수 응답 시점과 정산 완료 시점이 다릅니다.
4. **조회 데이터를 갱신할 때** Archive 방식에서는 [`ArchiveOrderQueryFeedWorker`](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/archive/ArchiveOrderQueryFeedWorker.kt)가 확정된 구간을 읽어 [`OrderQueryFeedStore`](../app-trading-query/src/main/kotlin/com/exchange/core/api/trading/application/port/OrderQueryFeedStore.kt)에 반영을 요청합니다. PostgreSQL 구현인 [`PostgresOrderQueryFeedStore`](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresOrderQueryFeedStore.kt)에서 원본과 순서를 검증하고 반영 위치를 관리합니다. 실시간 원본을 읽는 구성은 [`OrderQueryFeedWorker`](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/OrderQueryFeedWorker.kt)에서 시작합니다.
5. **체결 내역을 요청하면** [`OrderQueryUseCaseImpl`](../app-trading-query/src/main/kotlin/com/exchange/core/api/trading/application/OrderQueryUseCaseImpl.kt)의 `getFills`는 읽기 전용 `REPEATABLE_READ` 트랜잭션에서 진행 상태와 체결, 정산 기록을 읽습니다. 같은 응답에 서로 다른 시점의 값이 섞이지 않도록 합니다.

### 원장과 공개 시세

- **원장에 Kafka 발행을 켜면** [`ArchiveLedgerPublicationSource`](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/ledger/ArchiveLedgerPublicationSource.kt)가 넘긴 분개와 발행 위치를 [`KafkaFundsLedgerPublisher`](../app-ledger-stream/src/main/kotlin/com/exchange/core/api/ledger/stream/infrastructure/kafka/KafkaFundsLedgerPublisher.kt)가 하나의 Kafka 트랜잭션으로 커밋합니다. 저장 쪽에서는 [`KafkaFundsLedgerIngestionWorker`](../app-ledger-stream/src/main/kotlin/com/exchange/core/api/ledger/stream/infrastructure/kafka/KafkaFundsLedgerIngestionWorker.kt)가 [`FundsLedgerIngestionStore`](../app-ledger-stream/src/main/kotlin/com/exchange/core/api/ledger/stream/application/port/FundsLedgerIngestionStore.kt)에 쓰기를 요청합니다. [`PostgresFundsLedgerIngestionStore`](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresFundsLedgerIngestionStore.kt)는 PostgreSQL의 분개와 저장 위치를 함께 갱신합니다. 그래서 발행이 끝난 뒤 DB가 중단돼도 저장 작업은 DB가 마지막으로 커밋한 다음 오프셋부터 읽습니다. [저장 경로 전환 조건](../app-api/src/main/kotlin/com/exchange/core/api/config/KafkaLedgerIngestionConfig.kt)을 확인하면 기존 쓰기와 Kafka 쓰기를 어디서 나누는지 알 수 있습니다.
- **공개 시세**는 HTTP와 WebSocket이 [같은 유스케이스](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/application/PublicMarketDataUseCase.kt)를 거쳐 [시세 조회 포트](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/application/port/PublicMarketDataReader.kt)를 호출합니다. [Spring 설정](../app-api/src/main/kotlin/com/exchange/core/api/config/MarketDataQueryConfig.kt)이 기동 시 조회 원본을 고릅니다.
  - 공개 시세 전용 WAS는 [Redis](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/infrastructure/redis/RedisMarketDataCache.kt)만 읽습니다. 거래 WAS의 [캐시 갱신 작업](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/infrastructure/redis/RedisMarketDataCacheWorker.kt)이 조회 모델을 읽어 시세를 발행합니다.
  - Redis를 설정하지 않은 거래 WAS에서는 [거래 조회 어댑터](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/infrastructure/query/ProjectedMarketDataReader.kt)가 설정된 마켓을 조회합니다. 활성 마켓 목록은 원본이 준비되지 않았으므로 503을 반환합니다.

### 분리 클러스터와 DB 주문 경로의 차이

- **매칭과 원장**  분리 클러스터에서는 [역할별 조립 코드](../domain-trading/src/main/kotlin/com/exchange/core/trading/runtime/TradingRoleAssembly.kt)가 자금 상태와 매칭 상태를 각각 만듭니다. 이 경로에서 사용하는 주문장은 `domain-matching`에, 잔고와 분개는 `domain-ledger`에 있습니다.
- **DB 기반 주문**  `app-matching`과 `app-ledger`는 [지정가 GTC 유스케이스](../app-order/src/main/kotlin/com/exchange/core/api/order/application/SubmitOrderUseCaseImpl.kt)에서 프로세스 내부 매칭과 잔고 저장을 맡습니다. 이 조합은 [주문 테스트 설정](../app-api/src/test/kotlin/com/exchange/core/api/config/OrderApplicationConfig.kt)과 [원장 테스트 설정](../app-api/src/test/kotlin/com/exchange/core/api/config/LedgerPersistenceConfig.kt)에서 확인할 수 있습니다. v3 접수 요청은 이 경로를 거치지 않습니다.
- **거래 이력과 복구**  [통합 노드](../app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/bootstrap/DevelopmentFundingNode.kt)가 RocksDB 이력을 여는 조건과 [분리 노드의 역할별 스냅샷](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitRoleSnapshots.kt)은 다릅니다. 외부 복구 보호를 켜면 [복구 설정](../app-api/src/main/kotlin/com/exchange/core/api/config/RemoteRecoveryGateConfig.kt)에서 응답에 필요한 복구 근거를 검사합니다.

## 도메인에서 결정하는 것

아래부터는 화살표가 **컴파일할 때 참조하는 방향**입니다. `domain-trading`은 7개 도메인을 사용합니다. 나머지 한 모듈인 `domain-market-data`는 공개 호가와 봉을 계산하며 거래 상태를 참조하지 않습니다. 9개 도메인은 모두 Kotlin/JVM과 JDK로 동작합니다.

[![아홉 도메인이 담당하는 규칙과 Gradle 직접 의존 22개](../.github/assets/domain-dependencies.svg)](../.github/assets/domain-dependencies.svg)

한 계정에 매수 주문 두 건이 있으면 **계정의 동결액과 주문 한 건의 반환액**이 달라집니다. [부분 체결 후 취소 테스트](../domain-trading/src/test/kotlin/com/exchange/core/trading/CancellationCoreFlowTest.kt#L473)에서 잔고 1,000 중 첫 주문에 300, 다른 주문에 50을 예약합니다. 첫 주문이 100만큼 체결되면 계정에 묶인 금액은 250입니다. 첫 주문을 취소할 때는 200만 돌려줘야 합니다. 최종 가용액은 850이고 다른 주문에 예약한 50은 그대로 남습니다.

| 질문 | 결정하는 코드 |
| --- | --- |
| 어떤 단위로 주문하고 거래 대금을 계산하는가? | [`MarketDefinition`](../domain-market/src/main/kotlin/com/exchange/core/market/MarketDefinition.kt)이 가격과 수량의 간격을 검사하고 기준 자산의 소수 자릿수에 맞춰 대금을 계산합니다. |
| 어느 주문과 얼마만큼 체결됐는가? | [MatchingEngine](../domain-matching/src/main/kotlin/com/exchange/core/matching/engine/MatchingEngine.kt)이 유리한 가격부터 체결하고, 가격이 같으면 먼저 들어온 주문을 우선합니다. |
| 이번에 부과할 수수료와 다음 체결로 넘길 나머지는 얼마인가? | [TradingFeeCalculator](../domain-fee/src/main/kotlin/com/exchange/core/fee/TradingFeeCalculator.kt)가 이전 나머지를 포함해 계산합니다. |
| 이 주문에서 얼마를 돌려줄 수 있는가? | [OrderReservation.release](../domain-order/src/main/kotlin/com/exchange/core/order/reservation/OrderReservation.kt#L143)가 주문에 남은 예약액을 반환액으로 기록합니다. |
| 체결 뒤 잔고와 분개는 어떻게 바뀌는가? | [`OrderSettlementCalculator`](../domain-settlement/src/main/kotlin/com/exchange/core/settlement/OrderSettlementCalculator.kt)가 체결을 순서대로 계산합니다. [`LedgerTransaction`](../domain-ledger/src/main/kotlin/com/exchange/core/ledger/transaction/LedgerTransaction.kt)이 자산별 차변과 대변을 검사합니다. |
| 취소 잔액은 어디서 반영하는가? | [`SettlementRelease`](../domain-settlement/src/main/kotlin/com/exchange/core/settlement/SettlementRelease.kt)가 남은 예약과 잔고 변경을 계산하고 [`FundsOrderRelease`](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsOrderRelease.kt)가 취소 결과를 대조한 뒤 적용합니다. |
| 같은 결과가 다시 오면 또 반환하는가? | [FundsResultApplication](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsResultApplication.kt#L86)이 출처와 순번을 검사합니다. 중복 결과를 걸러 낸 후에만 취소나 정산을 적용합니다. |

## 모듈별 책임

### 거래 업무

| 모듈 | 책임 | 처음 읽을 코드 |
| --- | --- | --- |
| [`app-order`](../app-order/build.gradle.kts) | 주문 접수와 취소, 마켓 준비 여부, 예약 저장 계약 | [`BoundedTradingOrderUseCaseImpl`](../app-order/src/main/kotlin/com/exchange/core/api/order/application/BoundedTradingOrderUseCaseImpl.kt) |
| [`app-market`](../app-market/build.gradle.kts) | 관리자가 등록하는 마켓과 설정 버전 관리 | [`MarketConfigurationUseCaseImpl`](../app-market/src/main/kotlin/com/exchange/core/api/market/application/MarketConfigurationUseCaseImpl.kt) |
| [`app-matching`](../app-matching/build.gradle.kts) | 프로세스 안에서 매칭 명령을 실행하고 이벤트를 저장하는 경로 | [`MatchingCoordinator`](../app-matching/src/main/kotlin/com/exchange/core/api/matching/application/MatchingCoordinator.kt) |
| [`app-ledger`](../app-ledger/build.gradle.kts) | 잔고와 분개 저장, 초기 자금 준비, 원장 대사 | [`ReconcileLedgerUseCaseImpl`](../app-ledger/src/main/kotlin/com/exchange/core/api/ledger/application/ReconcileLedgerUseCaseImpl.kt) |
| [`app-market-data`](../app-market-data/build.gradle.kts) | 공개 마켓 목록, 호가, 현재가, 차트와 Redis 캐시 | [`PublicMarketDataUseCaseImpl`](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/application/PublicMarketDataUseCaseImpl.kt) |
| [`app-trading-query`](../app-trading-query/build.gradle.kts) | 거래 조회 모델, 조회 가능 여부, 읽기와 반영에 필요한 포트 | [`OrderQueryUseCaseImpl`](../app-trading-query/src/main/kotlin/com/exchange/core/api/trading/application/OrderQueryUseCaseImpl.kt) |
| [`app-ledger-stream`](../app-ledger-stream/build.gradle.kts) | 분개 발행과 저장의 진행 위치, Kafka 발행 및 수신 | [`FundsLedgerPublisher`](../app-ledger-stream/src/main/kotlin/com/exchange/core/api/ledger/stream/application/port/FundsLedgerPublisher.kt) |

### 거래 실행과 복구

| 모듈 | 책임 | 처음 읽을 코드 |
| --- | --- | --- |
| [`app-trading-gateway`](../app-trading-gateway/build.gradle.kts) | 접수 한도, 요청과 응답 연결, Aeron 세션 재연결 | [`BoundedAeronGateway`](../app-trading-gateway/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/gateway/bounded/BoundedAeronGateway.kt) |
| [`app-trading-engine`](../app-trading-engine/build.gradle.kts) | Aeron 명령 적용, 자금과 매칭 간 전달, Archive 읽기 | [`SplitTradingClusterAdapter`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitTradingClusterAdapter.kt) |
| [`app-trading-protocol`](../app-trading-protocol/build.gradle.kts) | 주문, 결과, 접수 메시지의 Protobuf 스키마와 인코딩 규칙 | [`SplitOrderDeliveryCodec`](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/order/SplitOrderDeliveryCodec.kt) |
| [`app-trading-history`](../app-trading-history/build.gradle.kts) | 기록 키와 스냅샷 형식, RocksDB 읽기와 쓰기 | [`RocksDbTradingHistoryStore`](../app-trading-history/src/main/kotlin/com/exchange/core/api/trading/infrastructure/history/RocksDbTradingHistoryStore.kt) |
| [`app-trading-recovery`](../app-trading-recovery/build.gradle.kts) | 복구 근거 검증, 복구 중 접수를 제한하는 조건 | [`SplitRecoveryAuthority`](../app-trading-recovery/src/main/kotlin/com/exchange/core/api/trading/infrastructure/recovery/gate/SplitRecoveryAuthority.kt) |

### 조회 반영과 조립

| 모듈 | 책임 | 처음 읽을 코드 |
| --- | --- | --- |
| [`app-trading-feed`](../app-trading-feed/build.gradle.kts) | 거래 원본을 읽고 조회 반영과 원장 발행에 필요한 데이터를 공급 | [`ArchiveOrderQueryFeedWorker`](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/archive/ArchiveOrderQueryFeedWorker.kt) |
| [`app-trading-projection`](../app-trading-projection/build.gradle.kts) | PostgreSQL에 거래 내역과 진행 위치를 기록하고 조회 포트를 구현 | [`PostgresOrderQueryFeedStore`](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresOrderQueryFeedStore.kt) |
| [`app-api`](../app-api/build.gradle.kts) | HTTP와 WebSocket, Spring 설정, 노드와 복구 도구의 실행 진입점 | [`BoundedTradingGatewayConfig`](../app-api/src/main/kotlin/com/exchange/core/api/config/BoundedTradingGatewayConfig.kt) |

## 모듈을 나누는 기준

- **업무 규칙**은 그 규칙으로 상태를 바꾸는 도메인에 둡니다. 예를 들어 주문별 예약의 남은 금액은 `domain-order`가, 계정에서 사용 가능한 잔고는 `domain-ledger`가 관리합니다. `domain-settlement`가 두 변경을 함께 계산하고 `domain-trading`이 적용 순서를 정합니다.
- **다른 업무에 요청할 때**는 유스케이스 인터페이스, `application.port`, `application.model`을 사용합니다. 저장소나 워커의 구현체 선택은 `app-api`에서 담당합니다. 예를 들어 시세 캐시는 [`CandlePublicationProgressReader`](../app-trading-query/src/main/kotlin/com/exchange/core/api/trading/application/port/CandlePublicationProgressReader.kt)를 받아 봉 반영 위치를 읽습니다. PostgreSQL 구현이 바뀌어도 Redis 발행 코드에 SQL이 들어가지 않습니다.
- **새 업무를 도입할 때**는 독립된 상태와 실패 후 재개 기준이 있는지 먼저 봅니다. 향후 지갑 입금을 붙인다면 체인에서 입금을 확정하는 기준과 거래소 원장에 입금을 기록하는 기준을 구분합니다. 입금 규칙과 노드 연결 코드는 지갑 쪽이 맡고, 잔고를 변경하는 일은 원장 계약을 거치도록 설계할 수 있습니다. 현재 지갑 모듈은 없습니다.

## Gradle 직접 의존성

왼쪽 모듈이 오른쪽 모듈을 `api` 또는 `implementation`으로 선언합니다. 각 행의 모듈 이름은 실제 빌드 설정으로 연결됩니다. 테스트 전용 의존성과 외부 라이브러리는 제외했습니다.

[![운영 모듈 24개의 직접 참조 141개. 행이 열을 참조하며 원은 api, 마름모는 implementation](../.github/assets/gradle-project-dependencies.svg)](../.github/assets/gradle-project-dependencies.svg)

그림은 **행에서 열로** 읽습니다. 예를 들어 02행 `app-trading-gateway`는 06열 `app-order`의 포트를 구현하기 위해 주문 모듈을 가져옵니다. 실행 중에는 주문 유스케이스가 그 포트를 호출합니다. 같은 방식으로 `app-trading-feed`와 `app-trading-projection`은 서로를 가져오지 않고 `app-trading-query`의 저장 계약을 공유합니다.

- **원**은 `api`입니다. 이 모듈을 가져오는 쪽의 컴파일 경로에도 해당 의존성이 포함됩니다.
- **마름모**는 `implementation`입니다. 이 선언은 의존성을 실행 경로에 포함하지만 이 모듈을 쓰는 쪽의 컴파일 경로에는 노출하지 않습니다.

| 모듈 | 애플리케이션 | 도메인 |
| --- | --- | --- |
| [`app-order`](../app-order/build.gradle.kts) | `app-matching`, `app-ledger` | `domain-trading`, `domain-settlement`, `domain-matching`, `domain-order`, `domain-fee`, `domain-ledger`, `domain-market`, `domain-common` |
| [`app-market`](../app-market/build.gradle.kts) | 없음 | `domain-trading`, `domain-order`, `domain-fee`, `domain-market`, `domain-common` |
| [`app-matching`](../app-matching/build.gradle.kts) | 없음 | `domain-matching`, `domain-order`, `domain-common` |
| [`app-ledger`](../app-ledger/build.gradle.kts) | 없음 | `domain-ledger`, `domain-common` |
| [`app-market-data`](../app-market-data/build.gradle.kts) | `app-trading-query` | `domain-trading`, `domain-order`, `domain-market-data`, `domain-market`, `domain-common` |
| [`app-trading-query`](../app-trading-query/build.gradle.kts) | 없음 | `domain-trading`, `domain-matching`, `domain-order`, `domain-fee`, `domain-ledger`, `domain-market-data`, `domain-market`, `domain-common` |
| [`app-ledger-stream`](../app-ledger-stream/build.gradle.kts) | `app-trading-protocol` | `domain-trading` |
| [`app-trading-gateway`](../app-trading-gateway/build.gradle.kts) | `app-order`, `app-trading-recovery`, `app-trading-engine`, `app-trading-protocol`, `app-trading-query`, `app-market` | `domain-trading`, `domain-order`, `domain-fee`, `domain-market`, `domain-common` |
| [`app-trading-engine`](../app-trading-engine/build.gradle.kts) | `app-trading-history`, `app-trading-protocol`, `app-market` | `domain-trading`, `domain-settlement`, `domain-matching`, `domain-order`, `domain-fee`, `domain-ledger`, `domain-market`, `domain-common` |
| [`app-trading-protocol`](../app-trading-protocol/build.gradle.kts) | 없음 | `domain-trading`, `domain-matching`, `domain-order`, `domain-fee`, `domain-ledger`, `domain-market`, `domain-common` |
| [`app-trading-history`](../app-trading-history/build.gradle.kts) | `app-trading-protocol` | `domain-trading`, `domain-settlement`, `domain-matching`, `domain-order`, `domain-fee`, `domain-ledger`, `domain-market`, `domain-common` |
| [`app-trading-recovery`](../app-trading-recovery/build.gradle.kts) | `app-trading-engine`, `app-trading-history` | `domain-trading`, `domain-settlement`, `domain-order`, `domain-fee` |
| [`app-trading-feed`](../app-trading-feed/build.gradle.kts) | `app-trading-recovery`, `app-trading-engine`, `app-ledger-stream`, `app-trading-protocol`, `app-trading-query` | `domain-trading`, `domain-order`, `domain-ledger`, `domain-market-data`, `domain-market`, `domain-common` |
| [`app-trading-projection`](../app-trading-projection/build.gradle.kts) | `app-ledger-stream`, `app-trading-protocol`, `app-trading-query` | `domain-trading`, `domain-matching`, `domain-order`, `domain-ledger`, `domain-market-data`, `domain-market`, `domain-common` |
| [`app-api`](../app-api/build.gradle.kts) | 다른 앱 14개 | 9개 전체 |
| [`domain-trading`](../domain-trading/build.gradle.kts) | 없음 | `domain-settlement`, `domain-matching`, `domain-order`, `domain-fee`, `domain-ledger`, `domain-market`, `domain-common` |
| [`domain-settlement`](../domain-settlement/build.gradle.kts) | 없음 | `domain-order`, `domain-fee`, `domain-ledger`, `domain-market`, `domain-common` |
| [`domain-matching`](../domain-matching/build.gradle.kts) | 없음 | `domain-order`, `domain-market`, `domain-common` |
| [`domain-order`](../domain-order/build.gradle.kts) | 없음 | `domain-fee`, `domain-market`, `domain-common` |
| [`domain-fee`](../domain-fee/build.gradle.kts) | 없음 | `domain-common` |
| [`domain-ledger`](../domain-ledger/build.gradle.kts) | 없음 | `domain-common` |
| [`domain-market-data`](../domain-market-data/build.gradle.kts) | 없음 | `domain-common` |
| [`domain-market`](../domain-market/build.gradle.kts) | 없음 | `domain-common` |
| [`domain-common`](../domain-common/build.gradle.kts) | 없음 | 없음 |

## 계산과 반영의 경계

### 마켓 등록과 활성화

고정 호가, DB에 등록한 최초 호가표, 발행된 정책은 모두 [`OrderRules`](../domain-market/src/main/kotlin/com/exchange/core/market/OrderRules.kt)로 계산합니다. `MarketDefinition`은 체결 수량 한 단위의 대금을 정확히 표현할 수 있는 가격 구간만 선택합니다. 자금과 매칭 노드는 주문에 고정한 규칙으로 [원주문과 부분 체결](krw-order-policy.md)을 검증합니다.

[`MarketCatalog`](../domain-market/src/main/kotlin/com/exchange/core/market/MarketCatalog.kt)는 마켓 ID와 거래쌍의 중복, 같은 자산의 소수 자릿수 충돌을 검사합니다. [`ConfiguredMarket`](../app-market/src/main/kotlin/com/exchange/core/api/market/application/model/ConfiguredMarket.kt)은 각 마켓의 거래 조건에 수수료 정책을 연결합니다. [`MarketRegistry`](../app-market/src/main/kotlin/com/exchange/core/api/market/application/model/MarketRegistry.kt)는 설정 버전과 지문을 보관하고 목록 검증과 조회를 `MarketCatalog`에 맡깁니다. 마켓을 추가할 때는 [`MarketActivationManifest`](../app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/market/MarketActivationManifest.kt)와 [`SplitTradingConfiguration`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/configuration/SplitTradingConfiguration.kt)이 [`TradingClusterManifest`](../domain-trading/src/main/kotlin/com/exchange/core/trading/request/topology/TradingClusterManifest.kt)의 `requireAppendOnlySuccessor`를 호출합니다. 기존 마켓의 순서와 거래 조건이 그대로인지 검사한 뒤 새 마켓을 준비합니다.

### 주문장과 공개 호가

[`OrderBook`](../domain-matching/src/main/kotlin/com/exchange/core/matching/book/OrderBook.kt)은 주문별로 체결할 상대를 고릅니다. [`MatchingOrderBook`](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/MatchingOrderBook.kt)은 확정된 결과가 기대한 매칭 스트림에서 왔는지 확인하고 가격대별 증감으로 변환합니다. [`PublicOrderBook`](../domain-market-data/src/main/kotlin/com/exchange/core/marketdata/book/PublicOrderBook.kt)은 그 증감을 순번대로 반영합니다. 중간에 음수 잔량이 나오면 모든 가격대와 반영 순번을 이전 상태로 유지합니다. 매수와 매도 상위 10개 가격만 공개하되, 다음 호가가 올라오도록 나머지 가격대도 보관합니다.

[`CandleAccumulator`](../domain-market-data/src/main/kotlin/com/exchange/core/marketdata/candle/CandleAccumulator.kt)는 정산된 체결을 UTC 기준으로 묶고 시각이 같으면 엔진 순번으로 시가와 종가를 정합니다. [`PostgresCandleProjection`](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresCandleProjection.kt)이 페이지마다 읽은 결과를 기존 봉과 병합하고 진행 위치를 기록합니다. Redis 발행과 WebSocket 구독은 각각 앱 모듈의 책임입니다.

### 체결 정산과 잔고 반영

1. [`FundsSettlementPreparation`](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsSettlementPreparation.kt)이 매칭 결과의 순번과 직전 엔진 순번을 확인합니다. [`MatchingResultValidation`](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingResultValidation.kt)은 주문 원본과 잔량 변화를 대조하고 [체결 순서와 수량](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingFillValidation.kt) 또는 [취소와 만료 조건](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingCancellationValidation.kt)을 검사합니다. [`FundsSettlementParticipants`](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsSettlementParticipants.kt)는 정산에 쓸 주문과 예약을 자금 엔진의 현재 상태에서 찾습니다.
2. [`OrderSettlementCalculator`](../domain-settlement/src/main/kotlin/com/exchange/core/settlement/OrderSettlementCalculator.kt)가 한 주문에 참여한 잔고와 예약만 읽습니다. 체결이 없을 때, 서로 다른 사용자 사이의 한 건, 잔고를 공유하거나 여러 번 체결될 때를 구분합니다. 한 주문의 예약 감소와 수수료 이월은 [`OrderFillSettlementCalculator`](../domain-order/src/main/kotlin/com/exchange/core/order/settlement/OrderFillSettlementCalculator.kt)가 계산합니다.
3. [`SettlementRelease`](../domain-settlement/src/main/kotlin/com/exchange/core/settlement/SettlementRelease.kt)는 미체결 전액 반환, 부분 체결 후 잔량 반환, 주문장 취소를 구분합니다. 부분 체결과 반환이 함께 일어나면 최초 잔고에서 최종 잔고로 바뀌는 내역을 한 건으로 합칩니다.
4. [`FundsResultApplication`](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsResultApplication.kt)이 검증을 마친 변경만 자금 상태에 반영합니다. `domain-trading`의 `trading.funding` 패키지에 있는 [`FundingSession`](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/state/FundingSession.kt)이 잔고, 활성 주문과 결과 처리 위치를 함께 관리합니다.

[`FundsSettlementRecording`](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsSettlementRecording.kt)은 조회 이력이나 복구용 원장이 필요하면 분개를 즉시 만들도록 결정합니다. 입력 계약 v2에서 서로 다른 두 사용자의 지정가 GTC 주문이 한 번 체결되고 결과에 다른 이벤트가 없으면 수수료를 별도로 검증할 수 있습니다. Archive를 재생할 때 주문 조회 이력을 수집하지 않고 지연 생성을 요청한 경우에는 [분개 생성을 미루는 경로](../domain-trading/src/test/kotlin/com/exchange/core/trading/FundsSingleFillLedgerTest.kt)도 있습니다. 검증 결과는 [`SingleFillProof`](../domain-settlement/src/main/kotlin/com/exchange/core/settlement/SingleFillProof.kt)로 반환합니다. 분개 목록이 비어 있어도 체결이 있을 수 있으므로 체결 수는 원본 결과에서 읽습니다.

### 예약한 주문은 언제 다시 보내나

[`OrderDispatchWindow`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/orders/OrderDispatchWindow.kt)는 마켓별로 매칭이 적용한 마지막 주문과 자금 로그까지 확인이 끝난 마지막 주문을 구분합니다. [`OrderDispatchReader`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/orders/OrderDispatchReader.kt)가 자금 로그에서 연속된 주문을 읽으면 [`OrderTransmission`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/orders/OrderTransmission.kt)이 전송 한도 안에서 매칭으로 보냅니다. 주문과 자금으로 돌려줄 ACK는 같은 한도를 씁니다.

가령 1번과 2번을 보낸 뒤 매칭이 1번만 처리하고 2번부터 대기하라는 응답을 보낼 수 있습니다. 묶음 전송에서는 1번의 ACK를 보관하고 2번을 먼저 한 건만 다시 보냅니다. 자금 로그에 1번까지 적용됐다고 기록되면 1번의 발송 자료를 지울 수 있습니다. 이때 주문의 예약금은 그대로입니다. [부분 적용 후 재전송 테스트](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/FundsOrderDeliveryAgentTest.kt#L236)와 [ACK가 막힌 동안의 전송 한도 테스트](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/FundsOrderDeliveryAgentTest.kt#L746)에서 두 경우를 확인할 수 있습니다.

### 매칭 결과를 언제 지울 수 있나

[`ResultSettlementWindow`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/results/ResultSettlementWindow.kt)에서는 마켓별로 아직 응답을 받지 못한 결과와 매칭 로그에 기록할 정산 확인을 구분합니다.

1. [`ResultReadProcessor`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/results/ResultReadProcessor.kt)가 읽은 결과의 출처와 순번을 검사합니다. [`ResultTransmission`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/results/ResultTransmission.kt)은 전송 건수와 바이트 한도 안에서 결과를 보내고, 전송이 거절되면 같은 프레임을 다시 사용합니다.
2. 자금이 5번까지 정산했다고 응답해도 매칭의 마지막 발급 순번이 5보다 작으면 원본을 다시 확인합니다. 발급 순번을 검증하면 [`SettlementAcknowledgements`](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/results/SettlementAcknowledgements.kt)가 정산된 결과만큼 전송 공간을 비웁니다. 매칭 엔진은 정산 확인을 자기 로그에 기록한 뒤에야 보관하던 결과를 지울 수 있습니다.
3. 조회용 원본을 지울 수 있는 순번은 조회 DB의 저장 위치로 정합니다. 실시간 수집에서 [`QueryFeedSession`](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/QueryFeedSession.kt)은 [원본과 DB의 진행 위치](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/QueryFeedVerifier.kt)를 대조하고 [원장](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/QueryLedgerProjector.kt)과 [주문, 체결, 정산 내역](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/QueryFeedProjector.kt)을 반영합니다. 정산 내역을 수집하는 경우 매칭 결과를 5번까지 저장해도 정산이 3번까지면 [매칭 원본에 보내는 확인](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/QueryFeedAcknowledgements.kt)은 3번까지입니다. [정산 확인 실패와 재시도 테스트](../app-trading-feed/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/QueryFeedSessionTest.kt)에서 이 순서를 볼 수 있습니다.

## 검증할 때

[모듈 의존 방향](../architecture-tests/src/test/kotlin/com/exchange/architecture/rules/ModuleDependencyDirection.kt)은 Gradle 선언과 컴파일된 참조를 모두 검사합니다. [`ApplicationPackageDirection`](../architecture-tests/src/test/kotlin/com/exchange/architecture/rules/ApplicationPackageDirection.kt)은 앱 패키지 사이의 순환과 다른 업무의 구현체 직접 참조를 검사합니다. [`ApplicationLayoutPolicy`](../architecture-tests/src/test/kotlin/com/exchange/architecture/policy/ApplicationLayoutPolicy.kt)에서 소스 위치와 패키지 역할을 확인할 수 있습니다.

[테스트 구성](../app-api/build.gradle.kts)은 운영 실행물과 검증용 실행물을 구분합니다. 프로토콜, 이력, 거래 엔진, 복구, 조회 반영에 필요한 공유 테스트 도구는 각 모듈의 `src/testFixtures`에 둡니다. Docker 검증에만 필요한 도구가 일반 노드 실행물에 들어가지 않도록 합니다.

### 거래 노드에 쓰이는 모듈을 바꿀 때

[`BoundedExecutionIdentity`](../app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/identity/BoundedExecutionIdentity.kt)는 거래 노드의 실행 코드와 [`order_admission.proto`](../app-trading-protocol/src/main/proto/order_admission.proto)의 Protobuf 파일 디스크립터에 각각 지문을 부여합니다. 모듈을 옮기면 메시지 형식이 같아도 실행 지문이 달라집니다. [`DevelopmentFundingSettings`](../app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/settings/DevelopmentFundingSettings.kt)는 지정된 매니페스트와 지문이 다르면 기동을 거절합니다. 이전 실행물로 만든 복구 자료와 새 실행물을 섞어 쓰지 않습니다.

거래 노드에서 새 모듈을 참조하면 지문 계산에 포함되는 클래스와 배포 구성을 함께 확인합니다. [`BoundedExecutionIdentityTest`](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/BoundedExecutionIdentityTest.kt)는 Kotlin과 생성된 Java 클래스를 한 JAR로 묶어도 같은 지문이 나오는지, 중복된 클래스나 비어 있는 구성 요소를 거절하는지 검증합니다.

### 이력 복원과 조회 재개

[`HistoryBatchWriter`](../app-trading-history/src/main/kotlin/com/exchange/core/api/trading/infrastructure/history/storage/HistoryBatchWriter.kt)는 RocksDB에 쓰는 동안에도 대기 중인 값을 조회할 수 있도록 실제 쓰기가 끝난 묶음만 대기열에서 제거합니다. [`HistorySnapshotSession`](../app-trading-history/src/main/kotlin/com/exchange/core/api/trading/infrastructure/history/storage/HistorySnapshotSession.kt)은 내보내기 전에 그 시점까지의 쓰기가 끝나기를 기다립니다. 복원은 시작한 스레드에서만 진행할 수 있고, 저장 순번과 누적 쓰기 용량을 함께 복원합니다.

단일 자금 엔진이 만료 시각이 있는 GTD 요청을 거절하면 [RocksDB 요청 이력](../app-trading-history/src/main/kotlin/com/exchange/core/api/trading/infrastructure/history/record/TradingHistoryCodec.kt)에 만료 시각까지 남깁니다. 이 거절 이력만 v3을 씁니다. 같은 토큰으로 만료 시각만 바꿔 다시 요청하면 기존 주문과 구분해야 하기 때문입니다. v1과 v2 기록은 계속 읽을 수 있습니다. 이전 프로그램은 v3을 읽지 못하며 과거에 누락된 만료 시각은 복원할 수 없습니다.

[Archive 수집기](../app-trading-feed/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/archive/ArchiveOrderQueryFeedWorker.kt)는 쓰기 직전에도 DB의 진행 위치를 잠금 안에서 대조합니다. DB가 이전 시점으로 돌아가면 조회를 중단하고 두 원본 로그를 다시 읽습니다. 원장 상한이 그대로인데 중간 분개가 사라졌다면 자동 복구를 중단합니다. 다른 WAS가 앞서 저장한 경우에는 중복 내용을 대조하고 최신 위치에서 대사를 마친 뒤 조회를 엽니다.

공개 마켓 목록을 바꿀 때는 새 버전의 호가, 현재가, 모든 주기의 차트가 필요합니다. [Redis 저장 스크립트](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/infrastructure/redis/MarketDataScripts.kt)는 검사를 통과한 값의 지문을 진행 위치와 함께 기록합니다. 목록 교체 시 원문이 바뀌었거나 지문이 없는 키가 있으면 기존 목록을 유지하고 다음 갱신을 기다립니다. 이전 방식으로 저장한 키도 정상 갱신 후 전환할 수 있습니다.

### 구조 검사

구조 검사와 결과 검증은 저장소 루트에서 함께 실행합니다.

```bash
./gradlew :architecture-tests:test :architecture-tests:verifyArchitectureReport
```
