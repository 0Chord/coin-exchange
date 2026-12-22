# 시장가 주문 구현·검증 기록 #226

기준은 Phase 3 통합 커밋 `cff103077645b4a9da99085060cd1932c3733c05`다. 로컬 구현·관련 검사·독립 리뷰를 완료했다. 원격 CI 결과는 이 문서의 로컬 검사 결과와 구분해 PR의 Actions에서 확인한다.

## 주문 한 건의 흐름

기존 WAS와 자금·매칭 클러스터를 재사용한다. `MARKET + IOC`는 지금 체결할 수 있는 부분만 처리하고 남은 예약을 반환한다. 기존 `LIMIT + GTC`는 미체결 잔량을 주문장에 유지한다.

```mermaid
flowchart TD
    A["WAS: 시장가 입력 확인"] --> B["자금: 설정·잔고 확인 후 예산 또는 수량 예약"]
    B --> C["자금 리더의 전송 작업: 예약 확정 주문 전달"]
    C --> D["매칭: 시작 호가·가격 보호·예산 안에서 체결하고 종료"]
    D --> E["매칭 리더의 전송 작업: 체결·종료 결과 전달"]
    E --> F["자금: 결과 검증 후 정산과 미사용 예약 반환"]
    F --> G["정산 확인을 매칭 로그에 반영 후 전송용 결과 정리"]
    D -. "확정 로그 재생" .-> H["같은 WAS의 조회 반영 작업"]
    F -. "확정 로그 재생" .-> H
    H --> I["PostgreSQL: 주문·체결·수수료·잔고 조회"]
```

`202`는 접수 확인이며 체결·반환 완료가 아니다. 주문 적용 확인은 주문 재전송 자료만 정리한다. 정산 확인은 자금 효과의 완료를 뜻하며, 매칭이 이 확인을 자기 로그에 기록한 뒤 결과 재전송 자료를 정리한다. 결과가 먼저 도착하면 검증·정산한 결과를 주문 적용 증거로도 사용한다.

공개 호가는 매칭 Archive를 재생해 WAS 메모리에 구성한다. 시장가는 기존 maker 잔량만 줄이며 새 대기 호가를 추가하지 않는다. PostgreSQL 저장과 공개 호가 메모리 갱신은 구분되는 조회 경로다.

## 입력·판단·결과

| 입력 또는 상황 | 판단과 결과 |
| --- | --- |
| 시장가 BUY | 수수료를 포함한 총지출 한도 `quoteBudget`을 예약한다. `price`·`quantity`는 받지 않는다. |
| 시장가 SELL | 판매 수량 `quantity`를 예약한다. `price`·`quoteBudget`은 받지 않는다. |
| 가격 보호 | 접수 시 고정한 설정 버전의 비율과 매칭 시작 최우선 반대 호가를 사용한다. BUY 상단·SELL 하단을 포함해 정확히 비교하며 체결마다 기준을 옮기지 않는다. |
| 설정 없음 | 보호 비율을 임의로 채우지 않는다. 해당 마켓의 시장가는 비활성이고 기존 지정가는 계속 지원한다. 비율 유효 범위는 0~9999 bps다. |
| 즉시 체결 후 잔여분 | 주문장에 남기지 않는다. 체결 목록과 종료 이유를 함께 보관하고 자금 정산에서 미사용 예약을 반환한다. |
| 빈 주문장 | 기준 가격 없이 체결 0건·유동성 없음으로 종료하고 전액 반환한다. 접수 전 거절과 구별한다. |
| 예산으로 다음 최소 수량을 살 수 없음 | 누적 실제 수수료까지 계산해 추가 체결을 멈춘다. 예산을 전부 쓴 것처럼 처리하지 않는다. |
| 가격 보호 경계 밖 | 남은 예산·수량이 있어도 추가 체결하지 않는다. 외부 기준 시세나 호가 조작을 판별하는 기능은 아니다. |
| 영구 결과 한도 초과 | 주문장을 바꾸기 전 전체 미실행 거절을 기록하고 전액 반환한다. 일부 체결 뒤 결과를 버리지 않는다. |
| 일시 보관 포화 | BUSY는 종료 확정이 아니다. 주문장을 바꾸거나 임의 반환하지 않고 공간 회수 뒤 처리한다. |
| 같은 토큰 재전송 | 최초 응답 보관 중 같은 원문이면 최초 결과, 예산·수량 등 원문 변경이면 충돌이다. ACK 퇴역·세대 변경 뒤에는 기존 차단 규칙을 적용한다. |

가격·동일 가격 FIFO와 maker 가격 체결은 기존 주문장을 사용한다. BUY 수량은 예산 최소 단위만큼 반복하지 않고 수량 step의 개수를 이진 탐색한다. 수수료는 실제 여러 체결의 나머지를 이어 계산하고 종료 때 임의로 올려 청구하지 않는다.

체결 정산과 미사용 예약 반환은 한 자금 명령에서 함께 검증·반영한다. 예상 검증 실패는 무변경으로 거절하고, 실제 반영 중 비정상 실패는 기존 차단 경계를 유지한다. 별도 사용자 취소나 새 JVM·서버를 추가하지 않았다.

## 실제 HTTP에서 확인한 숫자

숫자는 시험용 정수 단위이며 운영 마켓의 정밀도·보호 비율 기본값을 뜻하지 않는다.

| 사례 | 준비 | 확인한 결과 |
| --- | --- | --- |
| BUY | USDT 1000, 예산 300, 매도 100×1·110×1, taker 1%, 보호 10% | 대금 210 + 수수료 2 + 반환 88 = 300. 최종 USDT 788/예약 0, BTC 2개. 양쪽 주문의 체결 ID가 같고 공개 호가에 시장가 잔량이 없다. |
| BUY 정산 대기 | 매칭 결과 확정 후 정산 전달만 보류 | 체결 2개·종료는 보이지만 실제 수수료·반환 완료 값은 null. 잔고는 사용 가능 700/예약 300이다. |
| BUY 재시작·중복 | 미정산 지점 snapshot과 후속 로그, 같은 Archive·PostgreSQL로 재시작 | 재전송 전에 금융 효과가 이미 복원된다. 같은 토큰 재전송 뒤에도 분개·수수료·반환과 차트 거래량 2가 늘지 않는다. 최근 체결가는 110이다. |
| SELL | BTC 3개, 매수 100×1·90×1·89×1, 수수료 0, 보호 10% | 100·90에서 2개 체결·대금 190, BTC 1개 반환. 89 maker는 보존하고 재전송 뒤 분개가 늘지 않는다. |

[실제 HTTP·Archive·PostgreSQL 테스트](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/SplitFundsTradingHttpTest.kt)의 이름이 `시장가`로 시작하는 두 검사가 이 사례다. 기존 시험 도우미가 WAS·자금·매칭을 실행하며 PostgreSQL은 Testcontainers를 사용한다. 사용자가 서버를 따로 띄워 입력하는 시연 결과가 아니다.

조회는 BUY의 입력하지 않은 초기 수량을 체결량에서 역산하지 않는다. `price`·`initialQuantity`는 null이며 요청 예산·실제 체결량·대금·종료 이유를 보존한다. 수량형 SELL 전량 체결과 유동성·보호 경계로 끝난 부분 체결도 구별한다.

## 코드와 테스트를 읽는 순서

| 책임 | 코드 | 검증 |
| --- | --- | --- |
| 예산·수량 예약, 실제 소비 | [예약](../domain-order/src/main/kotlin/com/exchange/core/order/reservation/OrderReservation.kt), [체결 정산](../domain-order/src/main/kotlin/com/exchange/core/order/settlement/OrderFillSettlementCalculator.kt) | [예약 검사](../domain-order/src/test/kotlin/com/exchange/core/order/reservation/OrderReservationCalculatorTest.kt), [정산 검사](../domain-order/src/test/kotlin/com/exchange/core/order/settlement/OrderFillSettlementCalculatorTest.kt) |
| 가격 보호·FIFO·즉시 종료 | [매칭](../domain-matching/src/main/kotlin/com/exchange/core/matching/engine/MatchingEngine.kt), [예산 계산](../domain-matching/src/main/kotlin/com/exchange/core/matching/command/ValidatedMarketBuyOrder.kt#L17) | [시장가 매칭 검사](../domain-matching/src/test/kotlin/com/exchange/core/matching/engine/MarketOrderMatchingTest.kt) |
| 결과 검증·정산·반환·중복 | [자금 적용](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsResultApplication.kt), [결과 검증](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingResultValidation.kt) | [금융 결과 검사](../domain-trading/src/test/kotlin/com/exchange/core/trading/FundsResultMarketOrderValidationTest.kt), [복원·상한 검사](../domain-trading/src/test/kotlin/com/exchange/core/trading/MarketOrderRecoveryBoundaryTest.kt) |
| HTTP·전송·복원 | [HTTP 입력](../app-api/src/main/kotlin/com/exchange/core/api/trading/api/BoundedTradingOrderRequest.kt), [주문 codec](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/order/SplitOrderDeliveryCodec.kt), [결과 codec](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/result/SplitResultDeliveryCodec.kt) | [시장가 codec 검사](../app-trading-history/src/test/kotlin/com/exchange/core/api/trading/infrastructure/codec/MarketOrderCodecTest.kt), [snapshot 검사](../app-trading-history/src/test/kotlin/com/exchange/core/api/trading/infrastructure/history/BoundedTradingStateCodecTest.kt) |
| 조회·기존 DB | [조회 모델](../app-trading-query/src/main/kotlin/com/exchange/core/api/trading/application/model/order/OrderQueryRecord.kt), [DB 반영](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresOrderQueryFeedStore.kt), [V21 migration](../app-api/src/main/resources/db/migration/V21__add_market_order_query_fields.sql) | [실제 DB 검사](../app-trading-projection/src/test/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresOrderQueryFeedStoreTest.kt), [공개 호가 검사](../app-trading-feed/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/feed/PublicOrderBookTest.kt) |

제품 코드 외에는 기존 테스트 도우미의 nullable 입력 적응, 회귀 검사와 공개 종료 enum의 구조 검사 분류를 변경했다. 새 검증 서버나 배포 모드는 추가하지 않았다.

## 실행 결과와 재현

| 검사 묶음 | 실제 결과 |
| --- | --- |
| domain-order / domain-fee / domain-matching | 각각 89 / 39 / 179건, 실패·오류·skip 0 |
| 최종 독립 domain-trading | 저장소 481 + 별도 반례 8 = 489건, 실패·오류·skip 0 |
| 최종 독립 앱 | 19개 고유 클래스 208개 고유 사례, 실패·오류·skip 0. 기존 GTC HTTP 3건과 시장가 HTTP 2건 포함 |
| 초기 프로토콜·설정 / 조회·PostgreSQL 묶음 | 각각 147 / 102건의 유효 통과 근거. 최종 독립 앱 208건과 중복이 있으므로 합산하지 않음 |
| 구조·필수 실행 확인 | 388건, 실패·오류·skip 0. P01~P09 실행·성공 확인 |
| 스타일 / CI 분류 검사기 | ktlintCheck 통과 / Python 13건 통과 |

초기 프로토콜 147건은 첫 실행의 146건 성공과 history 검사 수정 후 해당 클래스 9건 재실행의 근거다. 기존 LIMIT 예약까지 새 버전으로 쓰던 writer를 되돌려 v1 바이트 보존을 확인했다. 버전 변조 검사는 새로 지원된 2를 다시 쓰던 무효 입력을 지원하지 않는 3으로 고쳤으며 예외 기대를 유지했다.

작성 대화를 상속하지 않은 도메인·앱 리뷰어가 고정 사본과 별도 실행 사본으로 검토했다. 발견한 동작 결함은 아래처럼 수정 후 재검증했다. 독립 외부 반례 8건은 로컬 보강 검사로 저장소 검사 수와 구분한다. 재현 명령의 대상은 저장소에 포함된 코드·테스트다.

- BUY 예산 원문 기록·ACK 회수의 8바이트 차이를 같은 계산으로 통일했다.
- 미전달 BUY의 취소 복원에서 빠진 예산을 보존했다.
- 활성 시장가의 최대 원문도 매칭 결과·조회 보관 상한 검사에 포함했다.
- 체결 정산들 뒤 최종 시장가 반환 한 건을 같은 원장 묶음에서 보존하고, 반환 크기도 결과 상한에 포함했다. 일반 반환 혼합·중간 반환은 계속 거절한다.
- 공개 종료 enum을 기존 공개 데이터 목록에 등록했고 엔진·저장소 직접 호출 금지 규칙은 유지했다.

CI 보완 전 코드·테스트 109개 파일은 최초 독립 검토 사본과 일치했다. 당시 정렬한 변경 파일별 SHA-256 JSON의 집계 지문은 `7479f6468f1e44c5e95d98c7e4b786aad5c5b59cc379e99e860af71773c69e0a`이며 게시용으로 정리한 이 문서는 제외한다. 이후 CI 수정은 아래 별도 검증 기록으로 구분한다.

저장소를 체크아웃한 루트 폴더에서 실행한다. PostgreSQL 통합 시험에는 Docker가 필요하다.

```sh
./gradlew -p . --no-daemon --max-workers=2 \
  :domain-order:test :domain-fee:test :domain-matching:test :domain-trading:test \
  :architecture-tests:test :architecture-tests:verifyArchitectureReport ktlintCheck

./gradlew -p . --no-daemon --max-workers=2 -PciTestGroup=general \
  :app-api:test --tests '*SplitFundsTradingHttpTest.시장가*'
```

앱의 codec/history/조회 검사는 해당 파일에 연결된 테스트를 실행하면 된다. CI는 저장소의 기존 검사 그룹과 보고서 확인을 그대로 사용한다. 이 결과를 향후 모든 장애·버그가 없다는 보장으로 확대하지 않는다.

## 호환성과 범위

- 새 제품 경로는 v3 HTTP와 분리 FUNDS/MATCHING이다. legacy HTTP와 기존 단일·통합 진입점은 시장가를 거절한다. 구형 v2에 기록된 미지원 MARKET 원문은 기존 업무 거절·재생을 위해 읽는다.
- bounded wire는 schema 87/version 3이다. 분리 codec은 현재 지원하는 입력 계약 1·2에서 새 원본·종료 사건을 구별한다. 임의 구버전 바이너리와의 혼합 운영은 보장하지 않는다.
- bounded snapshot은 2~4를 읽고 시장가 원문이 있으면 4를 쓴다. manifest는 보호 설정이 없으면 v1, 있으면 v2다. LIMIT 예약 history의 v1 형식을 유지하고 MARKET 예약은 v2로 보존한다.
- V21은 기존 조회 행·저장 batch의 새 필드를 null로 보완하고 누락 보호 설정을 비활성 null로 맞춘다. 기존 필드를 고치거나 운영 비율을 주입하지 않으며 기존 migration을 덮어쓰지 않았다.
- 지정가 IOC, FOK/GTD, 사용자별 가격 제한, 외부 시세 방어, 장시간 성능·전체 HA 행렬 재검증은 포함하지 않았다.
- 비차단 개선 의견: 로컬 시장가 후보 검증은 현재 매칭 계산을 재실행한다. 기존 같은 순번의 maker/FIFO 손상 탐지 계약을 유지하면서 직접 대조로 줄일 여지가 있다. 이번 기록은 시장가 성능 개선 근거가 아니다.


## #227 일반 검사 실패와 수정

[첫 CI 실행](https://github.com/0Chord/coin-exchange/actions/runs/46542472589)의 일반 앱 검사는 1,434건 중 7건 실패·3건 조건부 skip이었다. 클러스터·장애 검사 그룹과 구조 검사는 성공했다. 실패한 다섯 클래스를 로컬에서 실행해 43건 중 같은 7건의 실패를 재현했다. 초기 게시 전 선택 검사에 아래 기존 회귀가 빠져 있었다.

| 원인 | 수정과 유지한 검사 |
| --- | --- |
| V21 추가 뒤에도 마이그레이션 목록을 1~19로 기대 | 새 DB와 V9 이행 모두 정확한 `1~19 + 21` 목록을 검사한다. V20을 가정하지 않고 V9 설정 원문 보존도 유지한다. |
| 새 선택 필드 24·25를 기존 필수 필드 수와 혼동 | 스키마의 25개 필드와 기존 원문의 필수 23개를 구별한다. 각 필드 누락 거절과 새 예산 누락·가격/수량 충돌, 보호 비율 범위를 검사한다. |
| 기존 LIMIT 관찰에 `quoteBudget:null`을 추가 | 기존 출력은 그대로 보존하고 실제 예산이 있는 주문에만 예산 키를 남긴다. 시장가 BUY 거절 관찰에서도 예산 원문과 잔고 무변경을 확인한다. |
| 과거 identity의 스키마 지문이 현재도 같다고 단정 | 원본 바이너리를 바꾸지 않고, identity 형식 대조에서 실행물 1곳·스키마 2곳만 명시 치환한다. 과거 manifest/snapshot 바이트 대조와 다른 실행물·스키마 거절은 유지한다. |

위 다섯 클래스와 인접 codec·V21 실제 DB·시장가 HTTP 재시작을 포함한 **9개 클래스 101건이 실패·오류·skip 없이 통과**했고 app-api 스타일 검사도 성공했다. 이 101건은 초기 검사 묶음과 중복되므로 합산하지 않는다. 수정한 코드·테스트를 별도 고정 사본에서 독립 재검토했고, 수정된 네 클래스 39건도 직접 실행해 실패·오류·skip 없이 통과했다. 새 커밋의 원격 CI 결과는 PR Actions에서 별도로 확인한다.

저장소 루트에서 실패 회귀를 재현하는 명령:

```sh
./gradlew -p . --no-daemon --max-workers=2 -PciTestGroup=general :app-api:test \
  --tests '*OrderQueryConfigurationTest' \
  --tests '*DevelopmentFundingEventsTest' \
  --tests '*DevelopmentMarketMainTest' \
  --tests '*AdmissionMessageBoundaryTest' \
  --tests '*BoundedTradingRoleGoldenTest'
```
