# HTTP로 보낸 주문이 Aeron 엔진에 도착하는 흐름

## #142 · 현재 bounded HTTP 통합 검증

2026-11-01, `test/http-bounded-cluster/142`. 실제 제품 `TradingGatewayApplicationKt`와 `aeron-bounded-gateway` 프로필을 기동해 wire3 거래 노드 세 개를 호출한다. 아래 #148 설명은 legacy wire2의 기존 기록으로 보존한다.

이번 변경은 **테스트 전용 관찰·준비·판정·Docker 설정**이다. 제품 Controller·UseCase·Gateway·금융 계산 코드는 그대로 사용한다. 인증·인가, 원장 이력의 영속화·조회, 성능 측정은 포함하지 않는다. HTTP 202는 접수·예약 응답이며 실제 정산 완료는 따로 확인한다.

### 어디서 무엇이 실행되나

```text
호스트 JUnit: 실제 HTTP 요청과 결과 판정
  → Gateway 컨테이너: 제품 Spring main → UseCase → 실제 BoundedAeronClient
  → 거래 컨테이너 3개: 제품 설정 로더 → 제품 노드 → 예약·매칭·정산
  → 테스트 래퍼: 서비스 스레드에서 현재 상태와 적용 위치를 함께 회수
  → JUnit: 독립 손계산 + 세 사본 + 재전송 불변 비교
```

준비 도구는 동일 이미지/JDK에서 manifest를 만들고 Initialize·자금 준비 두 건만 직접 Aeron으로 보낸다. 사용자 epoch 발급과 주문은 HTTP를 거친다. 노드마다 JVM·Driver·기록 볼륨이 다르며, 같은 호스트의 컨테이너 내부 PID가 모두 1이어도 독립 프로세스다.

### 테스트 지도와 준비·실행·확인

| 테스트 | 준비와 실행 | 실제 검증 |
| --- | --- | --- |
| `BoundedHttpTradingClusterTest` | 실제 Docker 세 노드, sync `[2,2,2]`, LOCAL_QUORUM. 구매자 USDT 11,020·판매자 BTC 원시 수량 100,000,000 준비 후 실제 HTTP epoch·SELL·BUY·재전송·충돌 | 아래 단계별 HTTP 응답과 현재 금융 상태를 직접 확인한다. 대역 transport·가짜 Spring Config를 사용하지 않는다. |
| `BoundedHttpTradingAssertionsTest`의 정상 사례 | 세 member의 고정 정상 자료와 epoch 응답 | 독립 기대값과 모든 필수 phase의 판정이 통과한다. 실제 서버 실행을 대신하지 않는 판정 도구 검사다. |
| 같은 클래스의 단일 변형 검사 | 매번 통과한 정상 자료에서 한 필드만 바꾸는 35가지 입력 | 누락 member·잘못된 sync·수수료 31·필수 0 잔고 누락·오래된 capture·새 최초 identity·중복 Applied·overflow 등을 **해당 실패 코드**로 검출한다. 다른 이유의 예외로 통과하지 않는다. |
| 같은 클래스의 epoch 위치 검사 | 정상 epoch 응답에서 적용 위치만 제거 | 양수 엔진 적용 위치가 없으면 `HTTP_POSITION`으로 실패한다. |

1. **SELL:** 사용자가 매도 주문을 보낸다. HTTP 202·승인 순번 1을 확인하고, 세 노드의 매도 예약 100,000,000·대기 주문 한 건·체결 0·pending 0을 확인한다. 이 확인 뒤에 BUY를 보낸다.
2. **BUY:** HTTP 202·승인 순번 2를 받고 각 노드에서 체결 1건을 확인한다. 구매자 USDT 1,000/BTC 100,000,000, 판매자 USDT 9,990/BTC 0, 수수료 30, 모든 hold·활성 주문·예약·호가·pending 0을 확인한다. 수수료는 maker 0.1%·taker 0.2%의 손계산이다.
3. **재전송:** 같은 사용자·channel·epoch·sequence·본문으로 다시 보낸다. 최초 orderId와 두 승인 순번은 같고 새 적용 위치는 더 크다. 세 노드가 **그 새 위치 이후**에 도달한 뒤 현재 상태·Inbox·실행 횟수가 그대로인지 확인한다.
4. **내용 충돌:** 같은 요청의 가격만 20,000으로 바꾼다. HTTP 409/REQUEST_CONTENT_CONFLICT와 새 적용 위치 이후의 상태 불변을 확인한다. 새 요청으로 바꿔 자동 재시도하지 않는다.

이번에는 ACK를 보내지 않아 최초 receipt 두 건이 남는다. 실행 receipt는 SELL·BUY 각각 한 번, fillCount 합계 1이다. 현재 상태의 hash 일치와 명시적인 숫자를 모두 검사한다. 최종 사용된 잔고 행을 누락된 0으로 보정하지 않는다.

### 코드를 따라 읽는 순서

| 파일·함수 | 역할 |
| --- | --- |
| `BoundedHttpTradingClusterTest.kt` · `run()` | 실제 이미지·컨테이너·HTTP 입력·checkpoint 순서를 조정한다. |
| 같은 파일 · `post()` | 전송 전 요청을 기록하고 실제 HTTP 상태와 본문을 검사한다. 응답을 못 받으면 요청을 지우지 않고 미확인·전송 예외를 남긴다. |
| 같은 파일 · `awaitCapture()` | 매번 새로운 제어 label로 세 노드에 요청하고 해당 HTTP 적용 위치 이후까지 기다린다. |
| `BoundedHttpTradingNode.kt` · `BoundedHttpServiceObserver` | 실제 callback이 새로 만든 Applied만 최대 8건 기록한다. 상태와 `cluster.logPosition()`은 같은 서비스 스레드 경계에서 묶고 파일·JSON 출력은 제어 스레드에서 한다. |
| `BoundedHttpTradingAssertions.kt` | SELL/BUY/REPLAY/CONFLICT의 자금·시장 진행·Inbox·호가·실행·적용 위치를 명세 원시 정수로 대조한다. |
| `BoundedHttpTradingSetup.kt` | 동일 실행물/JDK의 manifest 생성과 초기화·자금 두 건 준비만 담당한다. |
| `bounded-http.compose.yml` | 기존 Compose 위에 bounded-only 프로필·manifest·관찰 래퍼와 독립 Driver를 배치한다. |

### 범위와 실행 근거

첫 정상 실행 `http-bounded-469e3610`에서 실제 HTTP 200/202/409, 세 노드의 최종 적용 위치 2432와 금융 상태 일치를 확인했다. Archive/Consensus 기록 합계 66,158,784바이트, 보존 진단물 약 284KB였다. 컨테이너·기록 볼륨·네트워크·이번 이미지 제거를 확인했다. 이 단일 거래 검사는 TPS나 지연 분포 측정이 아니다.

HTTP 응답을 받지 못한 요청도 원본을 남기며, 진단 수집이 자원 제거 기한을 소비하지 않도록 30초 중 제거용 20초를 확보한다. 로컬 HTTP 응답 지연·연결 실패 회귀 검사는 제품의 장애 복구 시험과 구분한다. 최종 회귀·독립 리뷰 결과는 상세 명세의 실행 기록과 함께 갱신한다.

예상과 실제 원장 경계를 구분한다. bounded 접수는 RESERVE 분개 객체 없이 잔고·예약을 변경하고, SETTLEMENT는 분개를 계산·검증한 뒤 전체 목록을 보관하지 않는다. 이 검사는 잔고·예약·수수료·체결·중복 방지를 확인하며, 전체 원장 항목의 영속 보관이나 분개별 대사를 주장하지 않는다.

```sh
cd /Users/0chord/.codex/worktrees/issue148-http-aeron/exchange-core
./gradlew :app-api:test --tests '*BoundedHttpTrading*Test' --no-daemon --max-workers=1 --console=plain
```

## #148 · 기존 legacy HTTP 연결 기록

이번 작업은 **#148 HTTP 접수 연결**이다. #129에서 만든 예약·매칭·정산 코드를 새로 만들지 않고, 실제 HTTP 요청을 그 코드로 연결한다. #142의 성능 측정 도구와 TPS 측정은 다음 작업이다.

작업 폴더: `/Users/0chord/.codex/worktrees/issue148-http-aeron/exchange-core`

브랜치: `feat/http-aeron-admission/148`

기준: 통합 `04d96687bfa283b6e88816941b0e1974dbfd7083` 이후의 로컬 변경.

## 먼저 이것만 보면 된다

- 요청은 `POST /api/trading/markets/BTC-USDT/orders`로 보낸다.
- HTTP 서버와 Aeron 클라이언트는 같은 JVM에 있다. 연결을 매 요청마다 만들지 않는다.
- 거래 노드 세 JVM이 같은 입력을 같은 순서로 처리한다. 돈과 주문장은 각 노드의 기존 메모리 상태에 있다.
- **202는 접수 승인이다.** 접수 뒤 별도 내부 실행 명령으로 매칭·정산이 이어진다. HTTP 응답을 체결 완료로 해석하지 않는다.
- RDB는 시작할 때 마켓 설정 버전·지문을 읽는 데 사용한다. 이 HTTP 주문으로 RDB 잔고를 예약하거나 정산하지 않는다.

```mermaid
flowchart TD
    H[사용자 HTTP 주문] --> C[Controller: DTO·필수 값 검사]
    C --> U[SubmitTradingOrderUseCase]
    U --> G[AeronOrderGateway: 대기 큐·응답 대응]
    G --> T[Aeron 클라이언트와 전용 MediaDriver]
    T --> L[기존 세 노드 거래 클러스터의 입력 로그]
    L --> A[기존 접수 처리: 예약·최초 결과]
    A --> R[접수 결과가 gateway로 돌아옴]
    R --> J[HTTP 202 승인 또는 업무 거절]
    A --> X[기존 내부 실행 명령을 다시 확정]
    X --> M[기존 매칭·정산: 주문장·잔고·원장 반영]
    D[RDB의 고정 마켓 버전·지문] -. 시작할 때만 .-> G
```

여기서 새 연결 부분은 HTTP 입력부터 gateway의 송수신·응답 대응까지다. 클러스터의 접수·자동 실행과 매칭·정산은 이미 있던 기능을 사용한다. Kafka, 조회용 DB 적재, 인증, 취소 전환은 추가하지 않았다.

## 실제 코드 읽는 순서

| 순서 | 코드 | 하는 일 |
| --- | --- | --- |
| 1 | `TradingGatewayApplication` | Aeron 접수 전용 Spring 서버를 연다. 기존 RDB 주문·취소 controller는 스캔하지 않는다. |
| 2 | `TradingGatewayConfig` | 시작할 때 RDB 설정을 읽고 gateway 하나와 use case를 조립한다. 버전·지문 없는 기본 설정으로는 시작하지 않는다. |
| 3 | `SubmitTradingOrderRequest` | JSON 필드를 타입으로 받고 Bean Validation을 적용한다. 원문 바이트를 직접 읽는 controller가 아니다. |
| 4 | `TradingOrderController.submit()` | 요청을 use case에 맡기고 결과 future가 완료되면 HTTP 상태·응답 DTO로 바꾼다. |
| 5 | `AeronOrderGateway.submit()` | 같은 사용자·요청 ID의 진행 중 원본을 비교하고, 마켓 정책을 붙인 Protobuf 명령을 한정된 큐에 넣는다. |
| 6 | `AeronOrderGateway.run()` | 연결을 소유하는 스레드 하나가 전송·응답 읽기·keepalive·시간 제한을 관리한다. HTTP 스레드가 연결을 함께 조작하지 않는다. |
| 7 | `AeronOrderTransport` | 실제 Aeron session과 MediaDriver를 사용해 바이트를 송수신한다. 전송과 접수 승인은 별개다. |
| 8 | `AeronOrderGateway.receive()` | 엔진 응답의 userId·requestId로 대기를 찾고 marketId·orderId도 대조한 뒤 해당 요청만 완료한다. |

관련 파일은 `app-api/src/main/kotlin/com/exchange/core/api/trading/api`, `trading/application`, `trading/infrastructure/aeron`과 `api/config/TradingGatewayConfig.kt`에 있다. 위 경로들은 저장소 루트 기준이다.

## 주문 한 건과 재전송

```json
{
  "requestId": "R1", "orderId": "O1", "userId": "BUYER",
  "side": "BUY", "orderType": "LIMIT", "timeInForce": "GTC",
  "price": 10000, "quantity": 100000000
}
```

BTC 수량 단위가 scale 8이면 `quantity=100000000`은 BTC 1개다. `price`는 기존 quote 정수 저장 단위이며 표시용 소수 금액을 새로 가정하지 않는다.

진행 중 같은 R1·같은 내용을 다시 보내면 같은 결과 대기를 공유한다. R1인데 가격을 바꾸면 `REQUEST_IN_FLIGHT_CONTENT_CONFLICT`로 409를 주고 추가 전송하지 않는다. 최초 처리가 끝난 뒤의 재전송·내용 충돌·새 요청의 주문 중복은 기존 엔진의 최초 결과 규칙이 판단한다. 마켓만 미등록 값으로 바꾼 재전송도 이 규칙을 우선한다. 미등록 마켓의 새 요청은 노드에서 문맥 불일치로 거절한다.

대기열 기본 한도는 1024건, 전송 후 결과 대기는 256건, 접수 결과 기한은 큐에 들어간 시점부터 5초다. 환경 설정으로 조정할 수 있고 시작 로그에 실제 값과 마켓 버전·지문을 남긴다.

| 결과 | 응답 | 돈에 대한 의미 |
| --- | --- | --- |
| 엔진 접수 승인 | 202 `ACCEPTED`, sequence | 예약이 승인됐다. 체결 완료를 뜻하지 않는다. |
| 잘못된 JSON·필수 값·숫자·enum | 400 `INVALID_INPUT` | 입력 단계 거절이다. |
| 원본 충돌·주문 중복 | 409 `REJECTED`, 구분된 reason | 추가 효과 없이 거절한다. |
| 잔고 부족·미지원 조건·마켓 불일치 | 422 `REJECTED` | 기존 업무 규칙의 거절이다. |
| 큐에 넣기 전 용량 초과 | 429 `NOT_SUBMITTED` | 클러스터로 전달하지 않았다. |
| 아직 연결되지 않음·종료 후 새 요청 | 503 `NOT_SUBMITTED` | 이번 요청을 전달하지 않았다. |
| 전달 후 결과 기한 만료 | 504 `OUTCOME_UNKNOWN` | 이미 반영됐을 수 있다. 취소·환불하지 않는다. |
| 전달됐을 수 있는 연결 오류 | 503 `OUTCOME_UNKNOWN` | 같은 식별자로 결과를 다시 확인해야 한다. |

결과를 모르는 요청의 ID를 같은 session에서 다른 원본에 바로 재사용하면, 늦은 승인 응답을 새 원본의 승인으로 착각할 수 있다. 그래서 기존 대기를 미확인으로 끝낸 뒤 **이전 session을 닫고**, 그 다음 대기 슬롯을 회수하고 새 연결을 연다. HTTP 연결이 닫혔다고 엔진 주문을 취소하지 않는다.

이전 연결을 닫은 뒤 교체 연결을 여는 데 실패하면 신규 접수는 계속 `503 NOT_SUBMITTED`로 거절하고 재연결을 반복한다. 각 실패 뒤 100ms를 쉬고 다음 시도 전에 종료 요청을 확인한다. 연결이 복구되면 새 요청을 받을 수 있지만, 기존 미확인 요청을 자동으로 다시 보내거나 승인으로 바꾸지는 않는다. 최초 기동의 연결 실패는 기존처럼 서버 시작 실패로 처리한다.

## 실제 세 노드 검사: 어떤 돈을 확인하나

[DockerHttpOrderAdmissionTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/DockerHttpOrderAdmissionTest.kt)는 테스트 JVM이 Docker를 준비한 뒤 실제 제품 gateway JVM 하나와 거래 노드 JVM 세 개를 별도 컨테이너에서 실행한다. PostgreSQL도 실제 Testcontainers 인스턴스다. 제품에 테스트 gate나 완료 조회 HTTP API를 넣지 않으며, 노드 결과 관찰은 기존 test 출력의 도구를 사용한다.

1. **준비:** 같은 RDB 마켓 버전·지문과 fileSyncLevel=2를 확인한다. 구매자 quote 11000, 판매자 BTC 1개를 엔진에 준비한다. 수수료는 0이다.
2. **실행:** SELL 1개 @10000을 HTTP로 접수하고 대기 주문 반영을 기다린다. 다음 BUY 1개 @10000도 HTTP로 보낸다.
3. **확인:** 각 요청은 202를 받고, 세 노드의 실제 결과에는 체결 1건·정산 1건이 있다. 구매자는 quote 1000·BTC 1개, 판매자는 quote 10000·BTC 0, 관련 예약은 0이다. `assertTradeCheckpoint()`가 이 고정 기대값을 직접 대조한다.
4. **재전송·거절:** 같은 승인 요청은 같은 sequence를 반환한다. 요청 원본 충돌·주문 중복·자금 부족·미지원 조건·잘못된 HTTP 입력을 보낸 뒤 경제 상태가 그대로인지 확인한다. 거절 뒤 새 정상 주문도 처리한다.
5. **동시 요청:** 여러 HTTP 요청을 함께 보낸다. 응답 DTO의 식별자만 비교하지 않고 각 요청의 HTTP sequence와 세 노드가 실제 기록한 접수 sequence까지 대조한다.
6. **응답 유실:** HTTP 요청을 쓴 뒤 응답을 읽지 않고 소켓을 닫는다. 노드 반영을 기다린 뒤 같은 ID로 다시 요청해 최초 sequence를 확인한다. 이 검사는 응답 유실 사례이며 네트워크 분할·리더 장애 검사는 아니다.
7. **격리:** 기존 RDB 주문·취소 URL이 실행되지 않고, 실제 RDB의 잔고·예약·원장·기존 매칭 사건 테이블이 전후 동일한지 비교한다. 모든 노드가 같은 로그 위치까지 적용했는지도 확인한다.

## 짧은 경계 검사: 기다리는 요청을 어떻게 보호하나

[AeronOrderGatewayTest](../app-trading-gateway/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/AeronOrderGatewayTest.kt)는 transport만 대역으로 바꾼다. 실제 gateway 소유 스레드와 실제 시간 제한은 실행한다. 따라서 실제 UDP 성능·복제 보장의 근거로 쓰지 않는다.

| 준비 → 실행 | 실제 확인 |
| --- | --- |
| 전송이 양수 위치 반환 → 엔진 응답을 보류 | future가 미완료다. 이후 응답을 넣어야 승인으로 완료된다. |
| 사용자·요청이 다른 3건 → 응답을 역순으로 넣음 | 해당 요청의 future만 올바른 sequence·거절 결과로 완료된다. |
| 같은 키의 미완료 주문 → 같은 원본과 바뀐 가격 제출 | 같은 원본은 같은 future, 다른 원본은 409 원인이며 전송 건수가 늘지 않는다. |
| 전송 한도 1·큐 한도 1 → 세 주문 제출 | 첫 건만 전송, 둘째 대기, 셋째만 미전달이다. 응답 뒤 둘째가 전송된다. |
| BACK_PRESSURED·ADMIN_ACTION → 재시도 | 최초 명령과 재시도 바이트가 동일하다. 새 요청·원장 ID를 만들지 않는다. |
| 실제 200ms 기한 만료 → 이전 연결 닫기를 잠시 보류 | 결과는 미확인이고, 그 동안 같은 키의 다른 원본은 거절된다. 닫힌 뒤 새 session에서만 제출된다. |
| 최초 결과 뒤 마켓만 미등록 값으로 변경 → 같은 키로 재전송 | 주문 원본은 그대로 노드로 전달하고 노드의 최초 요청 충돌 결과를 보존한다. 새 미등록 요청의 문맥 불일치와 구분한다. |
| 전송 후 연결 terminal 오류 → 새 연결 | 이전 대기는 미확인이다. 이전 응답은 새 대기를 완료시키지 않고 새 응답만 연결된다. |
| 연결 오류 또는 기한 만료 → 교체 연결 한 번 실패 → 다음 시도 성공 | 재연결 중 새 요청은 미전달이다. 복구 후 명시적으로 다시 보낸 요청만 전송되고, 이전 응답을 섞지 않으며 이전 미확인 결과도 유지한다. |
| 교체 연결이 계속 실패 → gateway 종료 | 교체 연결을 반복 시도하면서도 종료할 수 있다. 종료 뒤 새 요청은 미전달이다. |
| 미완료 주문이 있을 때 종료 → 새 주문 제출 | 미완료는 미확인, 새 주문은 미전달이다. |
| 연결 생성이 실패 | 생성자가 원인을 보존한 오류로 시작 실패를 알린다. |

[TradingOrderHttpTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/api/TradingOrderHttpTest.kt)는 실제 HTTP 포트를 사용하지만 gateway는 제어 가능한 대역이다. 9개 검사는 승인 대기와 식별자, 409 원인, 422 원인, 429·503·504 구분, 잘못된 본문의 400과 gateway 미호출, 기존 URL 격리, 기본 Boot 애플리케이션 검색을 각각 확인한다. JSON 검사는 소수·문자열·범위 초과·null·누락·잘못된 enum을 포함한다. 식별자에 숫자·불리언을 넣으면 400이며, 숫자처럼 생긴 정상 문자열은 그대로 보존한다.

[AeronGatewaySettingsTest](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/AeronGatewaySettingsTest.kt)의 5개 검사는 필수 설정과 기본값, 누락·공백·상대 경로 거절, 숫자 멤버 ID 중복·주소·포트 거절, 용량·기한 범위 거절, 허용 상한 반영을 확인한다. `0`과 `00`도 같은 멤버 ID로 본다.

기존 [ProductionBoundaryInputsTest](../architecture-tests/src/test/kotlin/com/exchange/architecture/ProductionBoundaryInputsTest.kt)에 4개 구조 사례를 추가했다. 새 HTTP 경로의 공개 원본·결과는 허용하되 controller의 JDBC·Aeron 구현 직접 참조, use case의 JDBC·Aeron 구현 참조, 공개 계약 안에 숨긴 JDBC 참조는 잡는다. 구조 예제의 위반 검출은 제품의 DB 동작 검증과 별개다.

## 실행과 남은 범위

```sh
cd /Users/0chord/.codex/worktrees/issue148-http-aeron/exchange-core
./gradlew :app-api:test --tests '*DockerHttpOrderAdmissionTest' --no-daemon --console=plain
```

직접 gateway를 실행하는 작업은 다음과 같다. 먼저 기존 거래 노드와 RDB 마켓 설정을 준비하고, 아래 환경을 실행 프로세스에 지정한다. 시작 자금 준비는 기존 개발 도구를 사용한다.

| 환경 변수 | 의미 |
| --- | --- |
| `TRADING_GATEWAY_RUN_ROOT` | 아직 존재하지 않는 절대 실행 경로. 이 gateway의 Driver만 보관하며 거래 노드의 Archive 경로를 공유하지 않는다. |
| `TRADING_GATEWAY_INGRESS_ENDPOINTS` | 노드의 `멤버ID=호스트:포트` 목록. gateway가 접근 가능한 주소를 사용한다. |
| `TRADING_GATEWAY_EGRESS_ENDPOINT` | 거래 노드가 gateway에 응답할 수 있는 `호스트:포트`. |
| `FUNDING_MARKET_DB_URL`, `FUNDING_MARKET_DB_USER`, `FUNDING_MARKET_DB_PASSWORD` | 기존 PostgreSQL 마켓 설정 조회 연결. 비밀번호를 명령 인자나 보고서에 출력하지 않는다. |
| `FUNDING_MARKET_CONFIG_VERSION`, `FUNDING_MARKET_CONFIG_SHA256` | 거래 노드와 동일한 고정 버전·원문 SHA-256. |
| `TRADING_GATEWAY_QUEUE_CAPACITY`, `TRADING_GATEWAY_MAX_IN_FLIGHT` | 생략하면 1024·256. |
| `TRADING_GATEWAY_RESULT_TIMEOUT_MS`, `TRADING_GATEWAY_STARTUP_TIMEOUT_MS` | 생략하면 결과 5000ms·최초 연결 10000ms. |

```sh
cd /Users/0chord/.codex/worktrees/issue148-http-aeron/exchange-core
./gradlew :app-api:runTradingGateway --no-daemon --console=plain
```

위 gateway는 계속 사용할 HTTP 접수 입구를 위한 별도 실행 구성이다. `bootRun`의 기존 RDB 실행을 Aeron 실행으로 오해하지 않게 구분한다. 기본 HTTP 포트는 Spring의 `SERVER_PORT`로 조정한다.

앞의 자동 통합 검사에는 Docker가 필요하다. 테스트가 실제 포트·DB·네 컨테이너를 준비하고 이 실행이 만든 컨테이너와 기록 볼륨을 정리한다. Compose 프로젝트 레이블로 남은 볼륨이 없는지 확인한다. 운영 거래 데이터에 개발용 시작 자금을 넣는 명령을 연결하지 않았다.

최초 게시 `9cc3542` 기준 집중 검사 25개(HTTP 9·연결 관리 10·설정 5·실제 세 노드 1)와 전체 빌드가 통과했다. 당시 실제 HTTP·세 노드 실행 보고서는 로컬의 `app-api/build/reports/aeron-http/http179299774849384ac250a`에 보관했다. 실행 보고서는 Git에 포함하지 않으며 위 명령으로 새 보고서를 만들 수 있다.

최초 게시 전 전체 실행:

```sh
cd /Users/0chord/.codex/worktrees/issue148-http-aeron/exchange-core
./gradlew build test :architecture-tests:verifyArchitectureReport --no-daemon --console=plain --continue --stacktrace
```

결과는 성공이며 당시 XML의 **1,486개 사례에서 실패·오류·건너뜀 0**을 확인했다. 이 실행에서는 app-api 644개를 다시 실행했고, 같은 소스에서 앞서 통과한 나머지 842개는 Gradle 결과를 재사용했다. 구조 검사의 필수 운영 검사 P01~P09 성공도 별도로 확인했다. Kotlin 형식 검사 역시 통과했다. 중간에 디스크 부족으로 Docker가 중단된 실행은 성공으로 세지 않았고, 공간 확보와 Docker 복구 뒤 재검사했다.

별도 컨텍스트의 독립 리뷰에서 실제 반례 두 건을 수정했다. 숫자·boolean 식별자를 문자열로 바꾸는 Jackson 동작은 400으로 차단했고, 미등록 마켓으로 바꾼 재전송도 노드의 최초 요청 충돌 판정을 보존한다. 재리뷰에서 실제 HTTP 및 실제 gateway·노드 어댑터·거래 상태 연결로 해소를 확인했다. 이후 실제 세 노드 검사에서 발견한 관찰 시점 차이는 완료 개수와 로그 위치를 함께 기다리도록 수정했다. 서로 다른 위치의 callbackTimestamp를 비교하지 않으며, 전체 상태 동일성 검사는 유지한다. 기록 재생에서 한 노드의 잔고를 바꾸면 여전히 불일치를 검출하는 것도 독립 확인했다.

초기 리뷰 대상은 로컬 검증 기록의 v3 manifest `05c2d9cd2f488005869fc78e005ab4363fdc5be0bca67fcdd60fdd87d05169e1`이었다. 이후 PR #149에서 발견된 문제와 변경분 검증은 다음 절에 구분한다. 위 결과는 로컬 실행 결과이며 원격 CI와 사람의 리뷰 결과는 PR에서 별도로 확인한다.

검사 기록은 노드·HTTP 요청·실제 DB 전후 대조를 포함한다. 실행 보고서의 `recordVolumesDeleted`는 종료 후 볼륨 조회까지 성공했을 때만 참이다.

다음은 #142에서 이 실제 HTTP 경로를 통해 접수 응답과 매칭·정산 완료 시간을 따로 측정하는 작업이다. 이번 기능 검사로 최대 TPS나 운영 HA·재해 복구가 입증된 것은 아니다.

## PR #149에서 확인한 문제와 수정

- **교체 연결 실패:** 연결 오류를 처리하던 중 새 연결도 실패하면 송수신 스레드가 종료되어, 클러스터가 복구돼도 모든 신규 요청을 계속 거절했다. 교체 연결 실패를 별도 재시도 루프에서 처리한다. 최초 기동 실패, 기존 요청의 미확인 결과, 이전 session을 닫은 뒤 키를 회수하는 순서는 유지한다.
- **CI 준비 파일 경쟁:** `MarketConfigurationHttpTestServer`가 준비 파일을 만든 뒤 포트 번호를 쓰는 사이에 테스트가 빈 파일을 읽어 `NumberFormatException`으로 실패했다. 같은 디렉터리의 임시 파일에 포트를 전부 쓴 뒤 `ATOMIC_MOVE`로 준비 파일을 공개한다. 기본 비활성화의 404와 DB 미기록 검사, 30초 준비 기한은 유지한다. 제품 코드의 HTTP 처리와는 별개인 테스트 서버 준비 방식 수정이다.

Gateway 회귀 테스트 세 개를 추가했다. 연결 오류 후 복구, 결과 기한 만료 후 복구, 교체 연결이 계속 실패할 때 종료를 각각 확인한다. 교체 연결을 한 번 실패시키고 복구를 허용한 뒤 새 요청이 정상 전송되는지, 예전 Future는 미확인으로 유지되는지, 늦은 예전 응답으로 새 Future가 완료되지 않는지 대조한다. 재연결 중의 요청은 `GATEWAY_UNAVAILABLE`이며 자동 재전송하지 않는다.

수정 전에는 연결 오류 후 복구와 반복 재연결 검사가 실패했다. 결과 기한 만료 후 한 번의 교체 실패는 기존 코드에서도 통과했으며 인접 경로의 회귀 검사로 유지한다. 수정 후 Gateway 13개와 실제 마켓 설정 HTTP 17개, 합계 30개가 실패·오류·건너뜀 없이 통과했다.

작성 대화를 상속하지 않은 별도 리뷰어가 고정 snapshot `9b7fb2dec4515c2e3f41ba1f7d154ab5afea106a`에서 변경한 코드·테스트 세 파일을 검토했다. Gateway 13개·마켓 설정 HTTP 17개·주문 HTTP 9개와 독립 probe 두 개, 합계 41개를 직접 실행해 통과했다. 교체 연결 생성 도중 종료하면 뒤늦게 열린 연결도 닫히고 주문을 보내지 않는지, 전송 중·큐 대기 중 요청이 교체 실패 뒤 자동 재전송되지 않는지도 확인했다. 검토 범위에서 추가 결함은 발견하지 않았다. 재연결 오류 주입은 실제 gateway 스레드와 transport 대역을 사용하며, 실제 거래 노드 중단·재기동 시험을 대신하지 않는다.

수정 후 위 전체 빌드 명령도 **6분 36초에 성공**했다. app-api 647개와 구조 검사 385개를 재실행했고, 변경 없는 도메인 457개는 기존 결과를 재사용했다. 최신 전체 XML은 **1,489개, 실패·오류·건너뜀 0**이며 Kotlin 형식 검사와 필수 운영 검사 P01~P09도 통과했다. 실제 HTTP·세 노드 보고서는 로컬 `app-api/build/reports/aeron-http/http1793000363223eec6c494`에 보관했고 관찰 오류·정리 실패가 없다. 집중 검사는 HTTP 9·연결 관리 13·설정 5·실제 세 노드 1, 합계 28개다. 원격 CI는 PR에 반영한 커밋의 실행 결과를 따로 확인한다.
