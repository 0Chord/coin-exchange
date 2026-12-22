# 정책 변경 뒤 원주문이 어떻게 처리됐나

2026년 12월 17일, `refactor/app-api-readability/18`의 로컬 변경으로 검증했다. [관리 API](trading-policy-admin.md)에는 환경 설정과 발행 절차를, [성능 측정](trading-policy-performance.md)에는 동적 정책의 추가 비용을 적었다. [검증 계획](trading-policy-verification.md)의 예시와 실제 실행한 실험을 구분한다.

## 두 WAS에서 정책 변경 전후로 주문하기

[PolicyManagementHttpTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/PolicyManagementHttpTest.kt)는 거래 WAS 두 개, 자금과 매칭 각각 세 멤버, PostgreSQL, Redis를 사용한다. 테스트 명령은 관리자 API를 거쳐 자금 로그에 도달한다. 두 WAS와 엔진을 그대로 둔 상태에서 다음 흐름을 실행했다. 가격과 수량은 테스트 마켓의 정수 단위다.

| 시점 | 요청과 결과 |
| --- | --- |
| 정책 P1 | 호가 간격 5, 최소 대금 5,000. alice의 매도 주문을 가격 5,005에 2개와 5,025에 1개 접수했다. |
| 정책 P2 | 호가 간격 10, 최소 대금 12,000. 두 계정을 PARTNER로 옮기고 maker 300ppm, taker 800ppm으로 바꿨다. 두 WAS에서 새 조건을 읽었다. |
| 같은 요청, 새 요청 | 이전 매도를 같은 토큰과 본문으로 보내자 최초 주문 ID가 돌아왔다. bob이 P1을 보고 보낸 새 매수는 `409 POLICY_CHANGED`로 거절됐다. 그 순번으로 P2를 확인한 매수를 보냈다. |
| 교차 체결 | bob의 매수 가격은 5,010, 수량은 3. 기존 주문 가격 5,005에 2개 체결됐다. 대금 10,010에 기존 매도자의 500ppm을 적용해 5, 새 매수자의 800ppm을 적용해 8을 부과했다. 새 호가 간격과 최소 대금을 이미 접수한 주문이나 부분 체결에 적용하지 않았다. |
| 잔량 반환 | 미체결 매도 1개와 매수 잔량 1개를 취소했다. 다른 WAS에 같은 취소를 다시 보냈을 때 각각 같은 취소 ID가 돌아왔다. |
| PostgreSQL 대조 | 접수한 주문 3개의 정책은 차례로 1, 1, 2였다. 체결은 1건이었다. alice의 BTC와 USDT 가용량은 1과 10,005, bob은 2와 19,982였다. 네 잔고의 예약량은 모두 0이었다. |
| 신규 주문의 경계 | P2를 보고 보낸 새 지정가 5,005는 `422 UNREPRESENTABLE_RESERVATION`으로 거절됐다. |

체결 내역과 잔고는 따로 반영된다. 두 WAS에서 두 계정의 BTC와 USDT 잔고를 각각 조회해 처음 받은 정상 응답의 기준 순번이 PostgreSQL 원장 마지막 순번인 8과 같은지 검사했다. 이때 가용량과 예약량을 기대값과 비교한 뒤 DB의 잔고 행도 대조했다.

같은 테스트 클래스에서 관리 DB 접속 중단, 결정 저장 권한 회수 후 재부여, Redis 중단과 초기화도 따로 주입했다. 관리 DB 장애 중 관리 요청은 503을 반환했으며, 이미 받은 거래 조건을 사용한 주문은 진행됐다. 결정 기록이 실패한 변경은 같은 순번으로 다시 발송해 한 번만 반영했다. 복구 뒤 두 WAS에서 게시한 버전을 대조했다.

## 장애를 어디에 넣었나

| 구분 | 실험과 대조 결과 |
| --- | --- |
| 자금과 매칭 리더 종료 | [PolicyClusterFailoverTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/PolicyClusterFailoverTest.kt). 한 Mac에서 독립 JVM 6개를 실행했다. 정책 조각을 모두 모은 뒤 확정 전에 자금 리더를, 새 매수 접수 뒤에는 매칭 리더를 강제 종료했다. 양쪽 모두 남은 두 멤버가 과반을 유지해 리더가 바뀌었다. 전체 프로세스를 다시 시작해 원장 지문도 대조했다. |
| 스냅샷과 로그 | 같은 클래스의 다른 시험에서 여섯 멤버를 한 JVM에 띄워 스냅샷 이후 로그를 재생했다. 이전 매도 가격 1,050은 새 간격 100에 맞지 않았다. 2개를 원래 가격에 체결했고 매도 수수료 21, 매수 수수료 42를 대조했다. 미체결 매도 3개를 돌려줬다. |
| 양쪽 원본 유실 | [PolicyRemoteRecoveryTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/PolicyRemoteRecoveryTest.kt). 단일 마켓에서 체결 결과 하나를 정산 전에 멈췄다. 자금과 매칭 두 JVM의 원본 저장소를 제거하고 같은 Mac의 별도 백업 경로에서 복원했다. 복원 전후의 누적 (주문 접수, 매칭 결과, 정산 처리, 원장 순번)은 (2, 2, 1, 5)에서 잔량 취소 후 (2, 3, 3, 7)이 됐다. 원주문과 취소를 재전송해도 최초 영수증이 유지됐다. 물리 서버 유실은 이 시험에 포함하지 않았다. |
| 신규 마켓 | [PolicyMarketActivationTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/PolicyMarketActivationTest.kt)와 [PolicyExpansionTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/PolicyExpansionTest.kt). 기존 마켓을 유지하면서 신규 마켓을 준비했다. 매칭에 먼저 반영한 뒤의 재시작과 양쪽 반영 후 스냅샷 복구를 검사했다. HTTP로 SUI-USDT를 추가할 때 `PREPARING`에서는 503, `OPEN` 이후에는 정상 접수를 대조했다. 기존 시장의 스트림 버전은 1, 신규 시장은 2였다. |
| 공개 시세 | [PolicyPublicationTest](../app-api/src/test/kotlin/com/exchange/core/api/marketdata/api/PolicyPublicationTest.kt)와 [PolicyFeedTransitionTest](../app-api/src/test/kotlin/com/exchange/core/api/marketdata/api/PolicyFeedTransitionTest.kt). 공개 WAS 두 대에서 거래가 없는 정책 변경, 기존 호가 보존, Redis 초기화 후 복구와 재구독을 검사했다. 공개 HTTP와 WebSocket 시험에는 적용된 정책과 호가 자료를 준비해 사용했다. 공개 WAS에 JDBC 데이터 소스가 없는 상태로 검사했다. Archive 소비와 변경 이력 복원은 피드 시험에서 다뤘다. |

## 재접수와 복구에 남겨야 하는 값

[TradingPolicyLifecycleTest](../domain-trading/src/test/kotlin/com/exchange/core/trading/TradingPolicyLifecycleTest.kt)에서 매수자가 10,000 중 3,005를 예약했다. 1,000에 하나를 체결하자 가용액 6,996과 예약액 2,004, 수수료 나머지 분자 500,000이 남았다. 호가와 등급을 변경하고 복원한 뒤 같은 매수가 maker로 두 개 더 체결됐다. 최종 가용액은 6,997, 기초 자산은 3이었다. 매도 잔량은 취소 후 재복원과 같은 토큰 재전송까지 마쳐 7개가 남았고 총 수수료 수익은 2였다.

| 다시 검사할 경계 | 실행한 검사 |
| --- | --- |
| 과거 마켓, 신규 거래가 중단된 자산, 등급 복귀 | [TradingPolicyMigrationTest](../domain-trading/src/test/kotlin/com/exchange/core/trading/TradingPolicyMigrationTest.kt)에서 초기 원화 구간 15개, 기존 주문의 체결과 반환, 회원 배정 해제, 복구 시 원문 변조를 다뤘다. |
| 원주문과 체결 단위 | [MixedRuleMatchingTest](../domain-matching/src/test/kotlin/com/exchange/core/matching/engine/MixedRuleMatchingTest.kt), [MixedRuleSettlementTest](../domain-settlement/src/test/kotlin/com/exchange/core/settlement/MixedRuleSettlementTest.kt), [TradingPolicyExpirationTest](../domain-trading/src/test/kotlin/com/exchange/core/trading/TradingPolicyExpirationTest.kt)에서 서로 다른 주문 규칙과 원래 만료 시각, 부분 체결과 취소를 다뤘다. |
| 정책 조각, 충돌, 순서 | [TradingPolicyDeliveryTest](../domain-trading/src/test/kotlin/com/exchange/core/trading/TradingPolicyDeliveryTest.kt)에서 조각 누락과 재전달, 폐기 이후 확정, 회원 하나의 버전 충돌을 검사했다. [PolicySchemaTest](../app-api/src/test/kotlin/com/exchange/core/api/market/infrastructure/persistence/PolicySchemaTest.kt)와 [PostgresPolicyStoreTest](../app-api/src/test/kotlin/com/exchange/core/api/market/infrastructure/persistence/PostgresPolicyStoreTest.kt)로 다른 거래소의 원장 단위를 섞거나 동일 번호의 요율표를 수정하지 못하는지 대조했다. |
| 기존 바이트와 신규 바이트 | [PolicyOriginTest](../domain-trading/src/test/kotlin/com/exchange/core/trading/PolicyOriginTest.kt), [PublishedPolicyCodecTest](../app-trading-protocol/src/test/kotlin/com/exchange/core/api/trading/infrastructure/codec/PublishedPolicyCodecTest.kt), [SplitResultDeliveryCodecTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/codec/SplitResultDeliveryCodecTest.kt)에서 주문과 정책을 결합한 지문, 전송 크기, 기존 결과의 원문 필수 조건과 신규 정책 결과의 입력 참조를 검사했다. |
| 브라우저 | [주문 조건 변경 시험](../frontend/tests/applied-policy.spec.ts)에서 공개 규칙과 내 수수료를 따로 표시하고, 조건 변경 뒤 원주문을 사용자 동의 없이 다시 보내지 않는지 검사한다. 브라우저 시험은 Vite 프록시와 시험용 HTTP 및 WebSocket 서버를 사용한다. |

## 적용 범위와 남는 비용

- 거래 DB의 스키마와 서명 키를 처음 배치할 때는 새 실행물이 필요하다. 현재 지원하는 형식 안의 정책 변경과 가동 중인 그룹에 마켓을 추가하는 경로를 시험했다. 이전 버전 실행물과 새 실행물의 혼합 클러스터, 자산의 원장 자릿수 변경, 신규 매칭 그룹 자동 생성은 이 결과에 포함하지 않는다.
- 최초 설계에서 검토한 선택 구간 전송 대신 주문 유형과 방향에 맞는 한도, 그 마켓의 구간표, 두 수수료율과 버전 출처를 저장한다. 수신 측은 원래 주문과 예약 산술을 복원하고 대조할 수 있다. V2에서 정책이 고정된 신규 입력과 첫 효과가 같은 경우 원문을 한 번만 보낸다. 상대 주문의 원문은 별도로 남긴다.
- 정책 변경 명령은 Ed25519 서명을 검사한다. 원주문 지문은 계보, 주문, 순번과 정책이 일치하는지 대조하는 값이다. 내부 통신망의 접근 제어는 배포 시 설정한다.
- 구간표와 회원 상태, 전달 버퍼에는 [상한](trading-policy-admin.md)이 있다. 조회나 리더 복구 시 현재 정책으로 과거 주문을 덮어쓰지 않는다. 같은 주문에 대한 지문 대조와 정책 복원을 줄인 뒤 단일 JVM에서 동적 경로의 초당 정산 결과 중앙값은 10,465건에서 15,868건으로 늘었다. 전송량은 주문당 1,746.28바이트로 유지했다. [측정 조건과 결과](trading-policy-performance.md)에서 실제 체결 수와 정산 결과 수를 구분했다.

## 같은 검사를 다시 실행하려면

저장소 루트에서 JDK 25와 Docker를 사용한다. 외부 복구 시험은 새 테스트 전용 디렉터리에만 원본을 만든다. 운영 데이터 경로를 전달할 필요가 없다.

```bash
cd /Users/0chord/Desktop/exchange-core
./gradlew :domain-trading:test --tests '*TradingPolicy*' --tests '*PolicyOriginTest'
./gradlew :app-api:test --tests '*PolicyManagementHttpTest' --tests '*PolicyMarketActivationTest' \
  --tests '*PolicyClusterFailoverTest' --tests '*PolicyRemoteRecoveryTest' --tests '*PolicyPublicationTest'
```

[테스트 기록과 종료 처리](test-artifact-retention.md)에서 Docker와 Aeron 임시 파일의 보관 범위를 확인할 수 있다.
