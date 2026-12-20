# Kafka 원장 발행과 저장의 배치 처리

[#240](https://github.com/0Chord/coin-exchange/pull/240)으로 전환한 BTC-USDT 원장 경로의 후속이다. Archive 프레임별 Kafka 커밋과 Kafka 레코드별 DB 커밋을 더 큰 묶음으로 바꿨다. 발행기가 자금 Archive의 확정 구간을 여러 번 읽을 때 검증한 재생 세션을 이어 쓴다.

## 처리 흐름과 보장

1. 자금 엔진이 예약과 정산을 적용하면 원장 순번이 생긴다. Kafka 발행기는 리더 적용 위치, 과반 확정 위치와 Archive 기록 위치를 모두 확인한 구간에서 원장 분개를 만든다. 같은 세션에서 다음 구간을 먼저 읽을 수 있으며 임기, 기록이나 카운터 세대가 바뀌면 직전 프레임을 대조하고 새 세션을 연다.
2. 연속된 분개와 마지막 발행 위치를 한 Kafka 트랜잭션에서 커밋한다. 전송에는 LZ4와 128KiB 생산자 배치를 사용한다. 커밋 직전에 발행권을 확인하고 종료나 응답 유실 뒤에는 새 발행기가 `read_committed` 위치를 기준으로 이어 간다. 기존 WAS 발행의 토픽과 개별 분개 레코드 형식은 유지한다.
3. 저장 작업은 연속 분개와 다음 소비 위치를 묶어 같은 PostgreSQL 트랜잭션으로 저장한다. 중복으로 들어온 순번에서 묶음을 끊고 기존 분개를 대조한다. 조회 반영도 묶음 단위로 커밋하고, 필요한 원장 순번이 DB에 없으면 금융 완료가 기다린다.
4. 자금·매칭 전송에는 접수 응답과 정산 경로의 할당을 줄이는 변경과 선택형 압축 포맷을 추가했다. 포맷은 클러스터 설정에 따라 선택하며 기본값은 꺼져 있다. 벤치마크의 팔로워 분개 전달과 묶음 Kafka 레코드는 별도 시험 토픽을 쓰는 시험 경로다.

## HTTP와 PostgreSQL을 포함한 기준선

200건/s의 입력에서 초기 Kafka 경유 엔진 정산은 196.6 TPS, Kafka 커밋은 83.4순번/s, PostgreSQL 저장은 77.8순번/s였다. 배치화 후 같은 목표 부하에서 엔진 정산 194.8 TPS, Kafka 커밋과 DB 저장은 각각 382.2순번/s를 관측했다. DB 재개 뒤 2,000순번을 저장하는 시간은 20.0초에서 3.30초로 줄었고, 마지막 잔고 대사는 DB 재개 후 50.49초에 끝났다. 두 실행 모두 원장 4,418순번과 최종 잔고를 대조했다.

1,000건/s 목표로 별도 실행한 HTTP 부하에서는 실제 최초 요청 455.4건/s, 정산 248.0 TPS, 정산 p99 3.94초였다. 이 수치에는 HTTP 접수와 PostgreSQL 반영을 함께 실행한 조건이 들어간다.

## Aeron 직접 입력과 Kafka 발행

M1 Pro 한 대의 Docker에서 자금·매칭 각각 3노드, 자금 1번과 매칭 2번 리더를 사용했다. Archive, 카탈로그와 Consensus는 `sync=2`, 엔진 미정산 한도는 1,024건이었다. 75만 건 예열 뒤 지정가 GTC를 포화 입력했고 HTTP와 PostgreSQL은 제외했다. Kafka는 한 브로커를 사용했다. 이 입력은 거래당 예약과 정산에 각각 한 원장 순번을 사용한다.

팔로워 전달을 끈 동일 이미지 60초 비교에서 검증한 Archive 재생 세션을 이어 쓰면 **재생 시작 413→1회, 정산 25,830→28,609 TPS, 정산 p99 188.4→161.7ms, Kafka 커밋 51,256→57,009순번/s**였다. 양쪽 모두 전량 정산했고 원장 순번과 최종 금융 상태가 맞았다. 시험에서는 읽기 목표 512KiB와 트랜잭션당 순번 상한 8,192를 사용했다. 일반 WAS의 설정은 기존 4MiB와 4,096이다.

### 5분 비교

각 비교 안에서는 같은 이미지를 사용했다. 아래 두 비교의 이미지와 시험 옵션은 서로 다르다.

| 비교 | Kafka | 접수 TPS | 정산 TPS | 정산 p95 / p99 | Kafka 커밋 순번/s |
| --- | --- | ---: | ---: | ---: | ---: |
| 팔로워 전달을 유지한 회차 | 끔 | 53,758 | 53,755 | 38.9 / 73.2ms | — |
| 팔로워 전달을 유지한 회차 | 켬 | 41,356 | 41,353 | 55.0 / 111.8ms | 82,478~82,825 |
| 최신 512칸 큐 시험 | 끔 | 42,709 | 42,706 | 53.4 / 126.1ms | — |
| 최신 512칸 큐 시험 | 켬 | 34,069 | 34,067 | 71.2 / 149.8ms | 47,126~47,333 |

| 최신 켬 회차 | 정산 TPS | Kafka 커밋 순번/s 하한 | 분말 미발행 순번 상한 |
| --- | ---: | ---: | ---: |
| 1분 | 26,950 | 52,863 | 64,576 |
| 2분 | 38,641 | 76,143 | 58,519 |
| 3분 | 39,361 | 77,627 | 46,418 |
| 4분 | 32,488 | 25,257 | 2,357,415 |
| 5분 | 32,895 | 0 | 6,304,857 |

팔로워 전달을 유지한 회차는 종료 0.505초 뒤 마지막 커밋을 관측했다. 원장 26,313,952순번과 체크포인트 5,186개를 대조했다. 최신 회차는 512칸 적용 큐의 깊이가 표본에서 413에 도달했고 그 다음 공유 메모리 버퍼가 가득 차 기존 Archive 재생으로 전환했다. 종료 76.089초 뒤 마지막 커밋을 관측했다. 원장 21,942,626순번과 체크포인트 4,021개를 `read_committed`로 대조했고, 양쪽 모두 전량 정산과 여섯 노드의 잔고, 예약, 수수료를 확인했다.

5분 평균 정산 5만 TPS와 Kafka 커밋 10만 순번/s를 동시에 달성한 회차는 없다. 최신 켬 회차에서 버퍼가 차기 시작한 원인과 최적화 경로의 재시도 수정은 남아 있다. 이 시험에는 Kafka 다중 브로커, HTTP·PostgreSQL을 함께 켠 장기 부하, 일반 WAS 설정의 5분 성능을 포함하지 않았다.

두 5분 비교는 로컬 시험 옵션을 조합한 이미지의 결과다. 아래 기록에 당시 실행 설정과 원장 감사 수치를 담았다. [비교 실행 설정, 원장 감사, 원본 보고서 SHA-256](results/kafka-ledger-throughput-239/published/direct-aeron-comparisons.json)

## 검증 지점

- [Archive 확정 구간과 경계 재검증](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/SplitFundsTradingHttpTest.kt)
- [Kafka 커밋 직전·직후 인계](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/KafkaFundsLedgerPublicationTest.kt)
- [PostgreSQL 저장, 재전송과 리더 교체](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/KafkaFundsLedgerPostgresTest.kt)
- [조회 묶음의 순번, 중복과 롤백](../app-trading-projection/src/test/kotlin/com/exchange/core/api/trading/infrastructure/persistence/PostgresOrderQueryFeedStoreTest.kt)
- [직접 입력 실행기와 Kafka 커밋 감사](../app-api/src/test/scripts/market-order-comparison.py)
