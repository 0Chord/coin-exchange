# #236 Kafka 원장을 PostgreSQL에 저장하고 재시작 후 이어가기

[이슈 #236][issue] 상세 명세. 기준은 [PR #237][publication-pr]이 들어간 `feature/phase-4/integration`의 `9c45af79`다. 아래는 구현과 검증에서 확인할 기준이다.

## 1. 이번에 끝낼 흐름

구매자가 300 USDT를 예약하고 그중 100 USDT가 체결된다. 잔량을 취소하면 자금 엔진이 200 USDT를 반환한다. #235 발행 작업이 반환 분개를 Kafka에 넣고, 이번 저장 작업이 **6번 반환 분개와 다음에 읽을 Kafka 위치**를 검증용 PostgreSQL에 함께 저장한다.

```mermaid
sequenceDiagram
    participant A as Archive 발행 작업
    participant K as Kafka 원장 토픽
    participant W as WAS 원장 저장 작업
    participant D as 검증용 PostgreSQL
    A->>K: #235에서 6번 반환 분개 200을 확정
    W->>D: 마지막 저장 순번과 다음 Kafka 위치 조회
    W->>K: 그 위치부터 커밋된 분개 읽기
    K-->>W: 6번 반환과 해당 Kafka 오프셋
    W->>D: 6번 분개와 다음 Kafka 위치를 한 트랜잭션으로 저장
    D-->>W: 커밋
    Note over W,D: 재시작하면 DB의 위치부터 이어 읽음
```

가령 DB가 5번까지 저장한 상태에서 Kafka 오프셋 42에 6번 반환이 왔다면, DB 커밋 뒤에는 **반환 분개 한 건과 다음 위치 43**이 함께 남는다. 아래 숫자는 설명용이다. 실제 시험은 Kafka가 반환한 오프셋을 사용한다.

| 멈춘 시점 | PostgreSQL에 남는 상태 | 저장 작업이 다시 시작하면 |
|---|---|---|
| 분개를 쓰고 DB 커밋 전 | 5번과 이전 Kafka 위치 | DB에 남은 위치에서 6번을 다시 읽는다. |
| DB 커밋 직후 결과를 확인하기 전 | 6번과 다음 Kafka 위치 | DB를 다시 읽어 7번이 들어오는 다음 구간부터 처리한다. |
| 동일한 6번이 새 Kafka 오프셋에 다시 도착 | 기존 6번 한 건 | 본문을 대조한 뒤 새 오프셋 다음으로 이동한다. 마지막 원장 순번은 6을 유지한다. |

## 2. 한 PR의 범위

- 기본 수용 시험은 자금 출처 하나, BTC-USDT 한 마켓, Kafka 브로커 한 대, 파티션 하나, 저장 작업 한 개를 사용한다. 추가 장애 시험의 배치는 6절에 기록했다.
- 기존 `app-api`에 설정으로 켜는 백그라운드 저장 작업을 연결한다. 기본값은 꺼짐이다. 검증에서는 기존 WAS 실행 방식과 `spring.datasource` 설정으로 **분리된 검증용 PostgreSQL**을 지정한다. 같은 DB의 소비자 이름만 바꿔서는 기존 원장과 분리되지 않는다. 검증 인스턴스에서 기존 Archive·라이브 원장 쓰기와 함께 켜는 조합은 기동 시 거절한다.
- 검증 DB는 기존 Flyway와 원장 테이블을 재사용한다. 검증 WAS를 켤 때 기존 원장 테이블이 참조하는 `feed_consumer`를 기존 초기화 경로로 등록한다. 동일한 자금 출처·마켓·스트림 설정을 쓰고 원장 행은 빈 상태로 시작한다. 기동에 제공한 노드 설정 파일은 초기화에 필요한 자금 출처와 마켓 구조를 읽는 데 사용한다. 저장 작업 자체는 Kafka에서 입력을 받는다. [기존 원장 테이블][ledger-table]
- 기존 사용자 조회·대사 경로 전환, Kafka Connect, 여러 저장 작업의 자동 인계, 장시간 DB 장애, 배치 튜닝과 전체 경로 성능 비교는 후속 범위다. PostgreSQL의 소비 위치는 #235 발행 위치나 거래 엔진의 접수·정산 상태를 갱신하지 않는다.

이 명세에서 선택한 첫 단위는 **기존 WAS에서 켤 수 있는 저장 작업과 Kafka 한 레코드 단위 커밋**이다. 속성 이름과 클래스 배치는 구현에서 기존 규칙에 맞춰 조정할 수 있다.

## 검증 WAS 설정

기존 발행 WAS의 PostgreSQL과 분리된 검증 DB를 준비한다. 같은 애플리케이션을 별도 검증 인스턴스로 기동하고 기존 데이터소스·거래 연결 설정에 다음 값을 추가한다.

```properties
exchange.order-query.source=live
exchange.order-query.archive-node-configs=/trading/funds.properties
exchange.ledger-ingestion.enabled=true
exchange.ledger-ingestion.bootstrap-servers=kafka:9092
exchange.ledger-ingestion.ledger-topic=funds-ledger
```

같은 인스턴스에서는 기존 `exchange.order-query.consumer-id`와 #235 발행 설정을 비워 둔다. 예시의 경로와 주소는 실행 환경의 값으로 지정한다. 기존 설정 목록도 사용할 수 있다. Kafka 저장 작업은 목록의 첫 자금 설정에서 자금 출처와 마켓 구성을 읽고, 분개는 Kafka에서 가져온다. 자금·매칭 노드 목록과 Archive 실행 경로 검사는 Archive를 직접 읽는 쪽에서 수행한다.

## 3. 구현 계약

### Kafka에서 읽는 범위

- 원장 토픽의 파티션 0을 직접 할당한다. `read_committed`로 읽고 자동 오프셋 커밋과 자동 위치 재설정을 끈다. 실제로 저장을 끝낸 **레코드의 Kafka 오프셋 + 1**을 다음 읽기 위치로 저장한다. 빈 조회나 아직 처리하지 않은 레코드를 포함한 소비 위치로 DB 위치를 올리지 않는다. [Kafka 소비자 API][kafka-consumer]
- 최초 DB에 원장과 재개 위치가 모두 없고 토픽 시작 오프셋이 0이면 0부터 읽는다. 첫 원장 순번은 1이어야 한다. 기존 원장은 있는데 재개 위치가 없으면 멈춘다. 시작과 재연결 시 토픽 이름·ID, 파티션과 DB 위치의 유효 범위를 확인한다. 토픽을 다시 만들어 ID가 달라졌거나 저장 위치가 보관 범위 밖이면 중단한다. 토픽 교체는 저장 작업을 멈춘 상태에서 진행한다. [Kafka 토픽 ID][topic-id]
- #235의 키와 `FundsLedgerBatchCodec`을 재사용한다. 키와 본문의 자금 출처가 모두 설정과 일치해야 한다. Kafka 제어 레코드나 취소된 트랜잭션 때문에 **Kafka 오프셋은 건너뛸 수 있다**. 처음 보는 원장 순번은 **DB 마지막 원장 순번 바로 다음**이어야 한다. 아직 열린 트랜잭션이 읽기 가능 범위를 가리면 위치를 유지한 채 기다린다. [발행 레코드 형식][publisher]

### PostgreSQL에서 함께 저장하는 것

- 검증 작업의 재개 위치 행에 자금 출처, 토픽 이름·ID, 파티션, 다음 Kafka 오프셋, DB에 저장한 마지막 연속 원장 순번을 기록한다. DB 쓰기 잠금 안에서 읽기 시작 때의 위치와 지금 위치가 일치하는지 대조한다. 앞선 작업의 결과가 나중에 확정된 위치를 덮어쓸 수 없다.
- 원장 행과 재개 위치를 같은 PostgreSQL 트랜잭션에서 커밋한다. 첫 구현은 Kafka 레코드 한 건씩 저장한다. 레코드 한 건 안에 여러 차변·대변 항목이 들어갈 수 있다.
- 기존 `PostgresOrderQueryFeedStore.applyLedgerPage`는 자체 커밋을 보장하고 외부 트랜잭션 참여를 거절한다. 기존 공개 메서드의 계약을 유지하면서, 그 안의 출처·순번·위치·본문 검증과 삽입 로직을 새 저장 경로에서 공유한다. 새 경로는 원장과 위치를 **한 트랜잭션**에 담는다. [기존 원장 페이지 저장][ledger-store]
- 동일 순번이 이미 있으면 Archive 위치와 분개 본문을 대조한다. 같으면 원장 행은 한 건으로 유지하고 **Kafka 위치만** 전진시킨다. 본문이나 원본 위치가 다르거나 원장 순번이 비면 원장과 위치를 모두 유지하고 멈춘다. 같은 Archive 위치의 연속 분개는 기존 규칙을 따른다. 출처가 다르거나 해석할 수 없는 레코드도 해당 위치에서 중단한다.
- DB 쓰기 실패나 커밋 여부를 알 수 없는 연결 오류가 발생하면 메모리의 소비 위치를 폐기한다. 재연결 후 PostgreSQL의 확정 위치에서 재개한다. 데이터 확인이 필요한 오류는 원인과 위치를 남기고 자동으로 건너뛰지 않는다.

## 4. 수용 사례

기존 #235 발행 시험과 PostgreSQL 통합 테스트 도구를 사용한다. **Gradle 테스트 안에서 실제 Kafka와 검증용 PostgreSQL을 실행**한다. 직접 저장 경로와 대조할 때는 동일한 확정 로그의 자금 출처·순번·Archive 위치·본문을 비교한다.

| 사례 | 검증할 결과 |
|---|---|
| DB 커밋 직후 저장 작업 중단 | 6번 반환이 실제 커밋됐으나 작업이 결과를 확인하기 전에 중단한다. 별도 DB 연결에서 반환 한 건과 실제 오프셋 + 1을 함께 확인한다. 새 작업이 **DB에 저장된 위치로 처음 읽기를 시작**하는 것을 관측한다. 이후 7번 예약까지 저장한다. |
| 원장 쓰기 뒤 위치 쓰기 실패 | 같은 PostgreSQL 트랜잭션에서 위치 쓰기를 실패시킨다. 별도 연결에서 신규 원장 행이 없고 위치도 이전 값인 것을 확인한다. 실패를 해제하고 재개하면 두 값이 함께 저장된다. |
| 중복과 충돌 | 같은 6번을 새 Kafka 오프셋으로 보낸다. 6번은 한 건이고 Kafka 위치만 전진한다. 같은 순번의 본문 또는 Archive 위치가 바뀌었거나 필요한 순번이 빠지면 원장과 위치에 변화가 없다. |
| Kafka 커밋 가시성과 오프셋 공백 | 커밋되지 않았거나 취소된 Kafka 분개는 DB에 들어가지 않고 위치도 유지된다. 올바른 다음 원장 순번이 더 큰 Kafka 오프셋에 커밋되면 저장된다. |
| 읽기 위치를 신뢰할 수 없는 경우 | 같은 이름의 새 토픽이거나 저장 위치가 토픽 보관 범위 밖이면 DB를 갱신하지 않는다. |
| WAS 설정과 기존 쓰기 | 새 설정으로 실행한 검증 WAS가 실제 분개를 저장한다. 설정이 꺼지면 저장 작업이 켜지지 않는다. 기존 원장 쓰기와의 동시 활성화를 거절하고, 기존 Archive·원장 저장 회귀 검사를 통과한다. |

200 반환의 독립 기대값은 6번 `RELEASE`의 구매자 USDT 예약 계정 차변 200과 사용 가능 계정 대변 200이다. 7번 `RESERVE`의 사용 가능 계정 차변과 예약 계정 대변은 각각 100이다. 수수료 0, 초기 1,000 기준으로 저장된 분개를 대조하면 6번 뒤에는 가용 900·예약 0, 7번 뒤에는 가용 800·예약 100이 된다. [기존 독립 기대값][example]

## 5. 구현 순서와 검사

1. 실제 PostgreSQL에서 **원장 삽입 후 위치 저장 실패가 두 값을 함께 롤백**하는 시험을 만든다. 기존 원장 검증·삽입 로직을 재사용한다.
2. Kafka 소비를 기존 WAS에 연결하고 실제 발행부터 DB 커밋·재시작·중복까지 검증한다.
3. 기존 원장 저장·발행 회귀, Kotlin 서식, CI 테스트 분류, 구조 검사를 확인한다.

```bash
cd "$(git rev-parse --show-toplevel)"
./gradlew --offline -PciTestGroup=general :app-api:test \
  --tests '*KafkaFundsLedgerPostgresTest' \
  --tests '*KafkaFundsLedgerBrokerRecoveryTest' \
  --tests '*KafkaFundsLedgerPostgresFailoverTest' \
  --tests '*KafkaFundsLedgerPublicationTest' \
  --tests '*PostgresOrderQueryFeedStoreTest' \
  --tests '*KafkaLedgerIngestionConfigTest' \
  --tests '*KafkaLedgerPublicationConfigTest' \
  :app-api:ktlintCheck :app-api:verifyCiTestPartition \
  :architecture-tests:test --tests '*ProductionArchitectureTest' --tests '*KafkaPublicationBoundaryTest' \
  :architecture-tests:verifyArchitectureReport --continue --console=plain

./gradlew --offline -PciTestGroup=general :app-api:test \
  --tests '*SplitFundsTradingHttpTest.PostgreSQL이 멈춘 동안 실제 삼대삼 거래와 리더 교체를 이어가고 Archive에서 복구한다' \
  --console=plain
```

## 6. 추가 장애 시험

BTC-USDT 한 마켓에서 300 USDT 예약, 100 USDT 체결, 200 USDT 반환, 100 USDT 재예약을 순서대로 처리한다. 복구 후 Kafka와 PostgreSQL의 원장 순번이 1~7이고, 6번 반환과 7번 재예약의 분개 본문과 Archive 위치가 일치하는지 확인한다. 구매자 잔액은 6번 뒤 가용 900·예약 0, 7번 뒤 가용 800·예약 100이다.

| 장애 | 복구 조건과 확인 기준 |
|---|---|
| Kafka 1대 중지 | Kafka가 꺼진 동안 자금 엔진의 6번 반환이 Archive에 확정된다. 같은 디스크와 주소로 브로커를 올리면 실행 중인 발행·저장 작업이 6번과 7번을 저장한다. |
| Kafka 기록 전체 유실 | 같은 이름의 빈 토픽을 새 클러스터에 만들면 기존 PostgreSQL을 쓰는 저장 작업이 출처 불일치로 중단한다. Archive를 명시적으로 다시 발행해 빈 검증 DB를 채우고, 이전 DB의 1~6번과 대조한 뒤 7번까지 저장한다. |
| Kafka 3대 중 원장 파티션 리더 강제 종료 | 원장·발행 위치 토픽의 복제 계수 3, 최소 동기 복제본 2, 생산자 `acks=all`을 사용한다. 새 파티션 리더가 선출되면 기존 Kafka 출처와 1~6번을 보존한 채 7번을 발행·저장한다. |
| 자금 리더 종료 | 자금 3노드·매칭 1노드에서 6번 반환이 과반 확정된 뒤 Kafka 발행 전에 자금 리더를 내린다. 새 리더의 Archive에서 얻은 6번·7번이 Kafka와 PostgreSQL에 한 번씩 남는다. |
| PostgreSQL 주 서버 중지 | WAL 수신을 끊어 복제본에는 5번까지만 남긴다. 기존 주 서버의 6번 커밋을 확인한 뒤 주 서버를 내리고 복제본을 승격한다. 실행 중인 저장 작업이 승격된 DB의 위치에서 6번·7번을 다시 읽고 커밋한다. |

2026-12-03 로컬 실행에서 장애 시험 5개를 포함한 앱 테스트 58개와 구조 검사 10개가 모두 통과했다. Kotlin 서식과 CI 테스트 분류도 통과했다. Kafka 4.2.0과 PostgreSQL 16 컨테이너, 실제 로컬 Aeron 노드를 사용했다.

- 자금 리더는 멤버 0·임기 0에서 멤버 2·임기 1로 바뀌었다. PostgreSQL의 마지막 원장 순번과 다음 Kafka 오프셋은 `5/9 → 6/11 → 7/13`으로 이어졌다.
- PostgreSQL 전환 때 같은 저장 작업은 주 서버가 없는 동안 오프셋 12의 7번 분개를 쓰지 못했다. 시험에서 복제본을 승격하자 두 주소가 설정된 JDBC 연결이 새 주 서버에 연결됐고, 작업은 복제본이 보존한 오프셋 9부터 다시 읽었다.
- 별도로 자금·매칭 3+3노드의 기존 HTTP 테스트도 통과했다. PostgreSQL이 중지된 동안 매칭 리더가 멤버 1·임기 0에서 멤버 0·임기 1로 바뀌었고, DB 재개 후 기존 Archive 조회 경로가 따라잡았다.

새 Kafka로 다시 쌓는 시험은 보존된 Archive와 빈 검증 DB의 명시적 복원을 전제로 한다. 운영 PostgreSQL의 자동 연결 변경, Archive와 Kafka의 원본이 모두 유실되는 경우, 관리형 DB의 자동 승격은 이번 로컬 시험의 범위 밖이다.

[issue]: https://github.com/0Chord/coin-exchange/issues/236
[publication-pr]: https://github.com/0Chord/coin-exchange/pull/237
[kafka-consumer]: https://kafka.apache.org/42/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html
[topic-id]: https://kafka.apache.org/42/javadoc/org/apache/kafka/clients/admin/TopicDescription.html#topicId()
[publisher]: https://github.com/0Chord/coin-exchange/blob/9c45af79fe52eb80e38f9416d256e8ddfa6b9c39/app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/kafka/KafkaFundsLedgerPublisher.kt#L65
[ledger-store]: https://github.com/0Chord/coin-exchange/blob/9c45af79fe52eb80e38f9416d256e8ddfa6b9c39/app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresOrderQueryFeedStore.kt#L396
[ledger-table]: https://github.com/0Chord/coin-exchange/blob/9c45af79fe52eb80e38f9416d256e8ddfa6b9c39/app-api/src/main/resources/db/migration/V15__create_funds_recovery_ledger.sql#L2
[example]: https://github.com/0Chord/coin-exchange/blob/9c45af79fe52eb80e38f9416d256e8ddfa6b9c39/app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/KafkaFundsLedgerPublicationTest.kt#L614

## 기존 Archive 원장 전환

[#239](https://github.com/0Chord/coin-exchange/issues/239)의 단일 마켓 전환은 기존 PostgreSQL 데이터소스와 Archive 조회 소비자 설정을 사용한다. Kafka 주소·토픽과 저장 활성화 설정을 지정하고, 확인하려는 기존 원장 마지막 순번을 `exchange.ledger-ingestion.cutover-through`에 넣는다. 예를 들어 순번 5에서 전환하는 설정은 다음과 같다.

```properties
exchange.order-query.source=archive
exchange.ledger-ingestion.enabled=true
exchange.ledger-ingestion.cutover-through=5
```

Kafka 보관 시작 위치부터 확정 분개 1번에서 설정 순번까지 읽고, PostgreSQL 잠금 안에서 마지막 순번과 누적 분개 지문을 대조한다. 대조가 일치하면 마지막 분개의 실제 Kafka 오프셋 + 1을 저장한다. 이 행이 커밋되는 순간부터 Kafka만 원장을 쓴다. 대조가 실패하면 기존 쓰기 권한을 보존한다. 재기동한 Kafka 저장기는 DB에 확정된 위치에서 재개한다.

Archive는 주문과 체결을 계속 반영한다. 각 정산에 해당하는 분개를 PostgreSQL에서 확인한 뒤 금융 완료를 표시한다. 원장 반영이 밀린 동안 잔고의 API는 따라잡는 중임을 표시하고, 조회용 잔고는 이미 커밋된 순번까지 반영한다.

실제 Aeron·Kafka·PostgreSQL 통합 시험에서 두 DB의 BTC-USDT 원장 1~5번을 비교한다. 6번 저장을 멈춘 채 취소와 후속 주문을 조회하고, 저장기를 재기동하면 6번 반환과 7번 재예약 뒤의 잔고를 각각 확인한다. 같은 분개를 새 Kafka 오프셋으로 다시 보내 기존 원장이 중복되지 않는지도 검증한다.

2026-12-03 로컬 최종 실행에서 앱 테스트 45개와 구조 검사 10개가 모두 통과했다. Kotlin 서식과 CI 테스트 분류도 통과했다. 아래 명령은 Java 25와 로컬 Docker에서 실행했다.

```bash
./gradlew -p "$(git rev-parse --show-toplevel)" --offline -PciTestGroup=general :app-api:test \
  --tests '*KafkaFundsLedgerCutoverTest' \
  --tests '*PostgresOrderQueryFeedStoreTest' \
  --tests '*KafkaFundsLedgerPostgresTest' \
  :app-api:ktlintCheck :app-api:verifyCiTestPartition \
  :architecture-tests:test --tests '*ProductionArchitectureTest' --tests '*KafkaPublicationBoundaryTest' \
  :architecture-tests:verifyArchitectureReport --continue --console=plain
```

별도 회귀 실행에서 같은 프레임에 들어 있는 정산 결과별 원장 순번과 자금·매칭 3+3노드의 PostgreSQL 중단 후 Archive 조회 재개를 확인했다. 운영 전환과 다중 마켓 전환, 장시간 Kafka 장애는 이번 시험 범위 밖이다.
