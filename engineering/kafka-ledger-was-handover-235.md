# 두 WAS 사이의 원장 발행 인계

[#235](https://github.com/0Chord/coin-exchange/issues/235)에서는 WAS의 백그라운드 작업이 자금 Archive에서 확정 분개를 재구성해 Kafka로 보낸다. HTTP 요청을 받은 WAS와 해당 분개를 발행하는 WAS는 달라도 된다. 자금 엔진의 정산 기준, HTTP 응답 요건, 기존 PostgreSQL 조회 경로는 그대로다. Kafka에서 PostgreSQL로 저장하는 작업은 [#236](https://github.com/0Chord/coin-exchange/issues/236)에 남긴다.

## 분개를 보내는 쪽이 알아야 할 것

자금 Archive를 재생하는 `ArchiveFundsLedgerPublication`은 시작할 때 `FundsLedgerPublisher.resumePosition()`으로 마지막 확정 위치를 읽는다. 이후 한 로그 위치의 연속 분개를 모아 `publish(frame)`을 호출한다. 프레임의 마지막 분개가 다음 복구에 쓸 위치와 순번을 정한다. 호출이 실패하면 같은 작업에서 다음 순번을 보내지 않는다.

Kafka 어댑터가 토픽, 직렬화, 트랜잭션, 이전 WAS의 커밋 거절을 맡는다. 다른 브로커를 붙일 때 Archive 쪽 호출은 그대로 쓸 수 있다. 새 어댑터도 분개와 발행 위치의 원자적 확정, 마지막 확정 위치 복구, 이전 발행자 차단을 보장해야 한다. 현재 구현된 브로커는 Kafka 하나다.

## 두 WAS에 같은 설정을 넣는다

기존 단일 마켓 Archive 조회 WAS의 설정에 아래 값을 추가한다. Spring 프로필이나 WAS별 담당자 지정은 없다.

```properties
exchange.ledger-publication.bootstrap-servers=kafka:9092
exchange.ledger-publication.ledger-topic=funds-ledger
exchange.ledger-publication.position-topic=funds-ledger-position
```

- 브로커 주소를 생략하면 발행기는 기동하지 않는다. 각 WAS에서 같은 자금 계보와 같은 두 토픽을 사용하고, 기존 설정의 자금 Archive에 접근할 수 있어야 한다. 예시는 한 호스트의 로컬 Archive 보호 모드용이다. 외부 복원 지점으로 접수를 보호하는 배포에서는 이 발행기를 함께 켤 수 없다.
- 서로 다른 토픽 두 개를 미리 만든다. 각각 파티션은 1개다. 원장 한 묶음은 약 2 MiB까지 커질 수 있다. 원장 토픽에 `max.message.bytes=3145728`(3 MiB)을 지정해 레코드 헤더 여유를 둔다. 다중 브로커를 구성할 때는 복제 읽기 한도도 함께 검토한다. 원장 토픽에는 분개 이력을 남기고, 위치 토픽은 출처별 마지막 기록이 남도록 `cleanup.policy=compact`를 사용한다. 브로커 한 대에서 시험할 때는 두 토픽과 트랜잭션 상태 및 소비자 오프셋 토픽의 복제 계수를 1로 맞추고 최소 동기 복제본도 1로 둔다.
- 새 토픽 쌍의 최초 기동에만 `exchange.ledger-publication.new-topics=true`를 두고, 첫 위치가 기록되면 기본값인 `false`로 되돌린다. 운영 중 발행 위치가 사라졌을 때 이 값을 켜서 건너뛰면 안 된다.

## 누가 어디서 이어가는가

WAS마다 같은 소비자 그룹에 들어간다. Kafka가 발행 위치 파티션을 할당한 WAS만 자금 Archive를 읽고 발행한다. 새 담당자는 자금 출처에 고정된 발행자 ID로 이전 트랜잭션을 정리하고, Kafka에서 마지막으로 커밋된 Archive 위치와 원장 순번을 읽는다. 보존한 Archive를 처음부터 그 위치까지 재생해 자금 상태를 복원한 뒤 다음 분개를 발행한다.

| A가 멈춘 시점 | B가 인계받아 확인할 순번 | B의 첫 발행 |
|---|---:|---|
| 6번 반환을 보냈지만 Kafka 커밋 전 | 5 | 6번 반환 200 |
| 6번 반환과 위치가 Kafka에 커밋된 직후 | 6 | 7번 예약 100 |

두 경우 모두 고객 자금의 반환은 이미 거래 엔진에서 끝났다. B가 재생하는 것은 그 결과의 기록이다. Kafka에서 `read_committed`로 읽어야 취소된 트랜잭션의 기록이 외부에 보이지 않는다. 브로커 1대의 디스크 유실, 여러 물리 호스트에서의 원격 Archive 접근, 처리량은 이 시험의 범위 밖이다.

## 통합 테스트에서 확인하는 경계

두 Spring Boot WAS를 같은 JVM의 서로 다른 HTTP 포트에 띄운다. 자금·매칭 노드, Kafka 브로커와 WAS가 기존에 사용하는 PostgreSQL은 실제로 실행한다. 시험용 발행자는 Kafka 전송을 그대로 수행하고, 6번 트랜잭션의 커밋을 호출하기 직전 또는 성공 응답을 받은 직후에만 현재 발행 스레드를 멈춘다. 전체 WAS 프로세스를 종료하는 시험은 아니다.

1. Kafka 그룹에서 두 WAS 중 하나만 위치 파티션을 맡았는지 확인한다. 300 예약 중 100의 정산이 Kafka에 커밋된 뒤, 한 WAS의 HTTP로 잔량 취소를 요청한다. 실제 6번 분개를 발행하던 WAS를 멈춘다.
2. 6번을 처리하던 WAS가 멈춘 동안 다른 WAS의 HTTP로 100을 새로 예약한다. 기존 담당자를 아직 깨우지 않은 상태에서 새 담당자가 7번까지 커밋해야 한다.
3. 기존 담당자를 깨운다. 커밋 전 멈춘 경우 늦은 커밋이 거절돼야 한다. 커밋 후 멈춘 경우 이미 성공한 요청의 응답 처리가 끝난다. 두 경우 모두 독립 소비자가 보는 전체 순번은 정확히 1~7이며, 6번 반환 200과 7번 예약 100의 분개 본문과 Archive 위치도 일치해야 한다.

최초 발행이 커밋 전에 끊기면 새 담당자가 같은 발행자 ID로 이전 트랜잭션을 정리한다. 최초 기동 설정에서 두 토픽의 시작 오프셋이 보존됐고 원장과 위치에 커밋된 기록이 없음을 끝까지 확인하면 1번부터 다시 발행한다. 둘 중 하나라도 확인할 수 없으면 발행을 중단한다.

### 실행 근거

```bash
cd "$(git rev-parse --show-toplevel)"
./gradlew --offline -PciTestGroup=general :app-api:test \
  --tests '*ArchiveFundsLedgerPublicationTest' --tests '*KafkaFundsLedgerPublicationTest' --tests '*KafkaLedgerPublicationConfigTest' \
  --tests '*SplitTradingClusterAdapterTest' \
  --tests '*SplitFundsTradingHttpTest.Archive 잔고는 부분 체결과 잔량 반환 뒤 재시작에도 유지된다' \
  :app-api:verifyCiTestPartition :app-api:ktlintCheck \
  :architecture-tests:test --tests '*ProductionArchitectureTest' --tests '*KafkaPublicationBoundaryTest' \
  --tests '*NamingPlacementPortTest' --tests '*NamingPlacementScopeTest' --tests '*NamingPlacementIntegrationTest' \
  --tests '*NamingPlacementSimplificationTest' --tests '*NamingPlacementRuleTest' :architecture-tests:ktlintCheck --console=plain
```

발행 계약을 분리한 시점에 위 범위에서 101건이 통과했다. 브로커 없는 Archive 발행 3건, 실제 Kafka 발행·복구 5건, WAS 설정 3건, 기존 Archive·HTTP 회귀 39건, 패키지 의존과 구조 규칙 51건이다. 건너뛴 테스트는 0건이다.

최초 기동 복구 테스트는 첫 트랜잭션을 커밋 직전에 중단하고, 새 발행자가 1번과 2번을 각각 한 번만 확정하는지 확인한다. 위치 토픽을 잃은 상태에서 기존 원장을 보존한 경우와 원장 앞부분을 잘라낸 경우에는 둘 다 재발행을 차단한다.
