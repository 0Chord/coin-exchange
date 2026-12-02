# 거래 상태·복구·성능 검증 요약 — #142

이 문서는 분할된 제품·복구·측정 변경을 모두 적용한 상태의 계약과 기존 검증 기록을 요약한다. 분리하면서 새 영어 주석과 설명을 한국어로 옮겼으며, 실행 로직은 유지했다. 아래 성능은 중간 단계 PR 각각의 성능이 아니다. 기존 설계·실험 문서 15개와 `engineering/results/`의 게시 근거 186개는 [원래 커밋 `3d1248d`](https://github.com/0Chord/coin-exchange/tree/3d1248dd76b514a34577272d65c22d961a437dfd/engineering)에 보존한다. 이 요약은 기존 실행 기록을 다시 연결한 문서이며 새 부하나 전체 코드의 새 검증을 뜻하지 않는다.

## 거래 계약

- 별도 bounded 경로는 현재 잔고·활성 예약·주문장·pending 실행·수수료 누계와 유한한 최초 응답을 보관한다. 기존 legacy 이력·RocksDB 경로도 유지한다.
- 요청은 사용자·채널·epoch·증가 순번으로 식별한다. 같은 토큰과 내용은 보관 중 최초 receipt를 재사용하고, 다른 내용은 충돌한다. ACK로 퇴역한 토큰을 새 주문으로 실행하지 않는다.
- 연속 ACK는 완료 응답 보관만 정리한다. 활성 maker 주문·그 주문의 예약 자금·현재 잔고는 유지하며, 이후 체결에 사용한다.
- BTC/USDT·SOL/USDT·SUI/USDT는 한 거래 클러스터의 공유 사용자 자금과 순차 처리 경계를 사용한다. 접수와 내부 Execute를 구분하고, 매칭·정산의 전체 관계를 검증한 뒤 반영한다.
- bounded HTTP DTO·비동기 Gateway·Protobuf/Aeron 경로를 추가한다. 최종 wire는 Protobuf이며 SBE 실험은 채택하지 않았다. 최종 성능 후보는 불변 매칭 결과 재사용(A)만 유지했다.

계약과 실패 경계의 원문은 [최종 리뷰 지도](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/trading-pr-review-142.md), [상태·복구 설계](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/aeron-trading-ha-code-design.md), [후보 채택·제외 기록](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/trading-candidate-validation-20261031.md)에 있다.

## 복구와 공개 성공의 경계

Snapshot format 2는 현재 금융 상태·Inbox·pending·FIFO·수수료 나머지·순번·격리 상태를 복원한다. Init manifest와 실행 지문을 고정하며, 복원 중 현재 RDB 정책으로 과거 정책을 덮어쓰지 않는다. 부분 Snapshot이나 다른 lineage·실행 identity를 준비 완료 상태로 채택하지 않는다.

선택적인 별도 복구본 보호 모드는 네 번째 ClusterBackup/Archive의 복원 가능한 prefix를 인증하고, 공개할 결과의 적용 위치가 그 prefix 안에 들어올 때까지 성공 공개를 보류한다. 승격에는 원본 프로세스와 저장소의 부재, backup writer 종료·잠금, manifest·Snapshot·tail 재검증, 하나의 target에 대한 authority claim이 필요하다. 로컬 quorum 모드에는 이 별도 저장 확인을 붙이지 않는다.

기존 최종 장애·복구 실행은 별도 JVM 테스트 2개에서 16개 조건을 확인했다. 리더 종료·최초 결과 재전송·Execute 전/공개 응답 전 종료·genesis 로그 복구·새 Driver 경로·부분 Snapshot·전체 재시작·다른 lineage 거절과, 원본 세 저장소 삭제 후 네 번째 사본만으로 복구하는 사례를 포함한다. [실행 집계](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/results/candidate-validation-20261031/completion-summary.json), [최종 검증 대조](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/results/candidate-validation-20261031/final-verification-audit.json)

같은 Mac의 분리된 Docker/JVM·경로 시험이다. 실제 별도 호스트·가용영역·물리 디스크 손실의 RPO0, 운영 fencing·권한 연동, 완성 Snapshot body와 등록 사이 중단, 실제 Archive tail 손상·세 사본 불일치 탐지는 이 기록으로 보장하지 않는다. production bounded main/config 시작과 HTTP→Aeron→별도 복구본 전체 연결도 미검증이다.

## 최종 코드의 직접 Aeron 10분 관측

2026-10-31의 최종 A 코드에서 측정 주문 21,294,294건을 최종 ACK까지 600.052195940초에 완료했다. 전체 경과 기준 평균은 **35,487.4 TPS**다.

| 클라이언트가 관측한 경계 | 전체 경과 기준 TPS | p95 | p99 |
|---|---:|---:|---:|
| 접수 응답 | 35,487.4 | 25.07 ms | 44.30 ms |
| 리더 매칭·정산 완료 | 35,487.4 | 45.42 ms | 79.36 ms |
| 세 사본 매칭·정산 완료 | 35,487.4 | 50.04 ms | 87.29 ms |

세 TPS는 같은 측정 주문 수를 구간 준비·집계·drain·마지막 ACK를 포함한 전체 시간으로 나눈 값이다. 지연은 전송 시도부터 각 응답·완료 표식 수신까지이며, 전체 표본을 합친 HdrHistogram 집계다. 구간 백분위의 평균이 아니다.

- 같은 Mac의 독립 Docker 노드 3개와 별도 클라이언트. 노드당 CPU 2개·메모리 2 GiB·최대 Heap 1,024 MiB, Archive/catalog/consensus sync `[2,2,2]`, MediaDriver `/dev/shm`.
- Protobuf bounded wire3·직접 Aeron, BTC/SOL/SUI 순환, 계정 2개·마켓별 maker 1개의 부분 체결 workload. 예열 20초는 집계에서 제외했다.
- 접수 미응답 512개·세 사본 금융 완료 미관측 1,024개 한도에서 계속 전송했다. 고정 초당 전송률이나 대량 계정·주문장 용량 시험이 아니다.
- HTTP Gateway·Kafka·원격 복구본 저장 확인·장애 주입은 측정에서 제외했다. 세 사본 완료 표식에는 테스트 TCP 전송·수신 대기가 포함된다.
- 최종 세 노드의 상태 지문·잔고·예약·수수료·maker 잔량·순번·ACK floor를 대조했다. pending·보관된 접수 결과·완료 collector 잔여는 0이었다.
- 드문 컨테이너 메모리 표본과 호스트 swap 증가를 기록했다. 한 호스트의 단회 10분 관측이며, 안정적인 5만 TPS·sub-ms p99·절대 최대 용량이나 A의 처리량 개선율을 입증하지 않는다.

[관측 보고서](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/trading-sustained-final-a-20261031.md), [수치 원문](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/results/sustained-final-a-20261031/summary.json), [실행 당시 600초 클라이언트·재현 절차](https://github.com/0Chord/coin-exchange/tree/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/results/sustained-final-a-20261031)

## 엔진 단독 진단과 검사 기록

최종 A의 엔진 단독 반복 진단 집계는 **73,432.81 TPS**였다. 기준/A 각각 새 JVM 3개에서 작은 유한 workload를 5회 실행하고, JVM별 마지막 3회의 중앙값을 다시 JVM 3개의 중앙값으로 집계했다. 호출마다 새 상태를 만든 진단이며 HTTP·Aeron 복제·저장·장기 지속 성능과 범위가 다르다. 이 수치를 앞의 세 노드 10분 결과와 합치거나 네트워크 처리량으로 쓰지 않는다. [집계 원문](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/results/candidate-validation-20261031/engine-repeated-summary.json)

기존 최종 회귀 집계 887개는 matching 156개·trading 276개의 동일 입력 `UP-TO-DATE` 재사용과 architecture 385개·선택 app-api 70개의 새 실행을 합친 값이다. Python 13개와 실제 장애·복구 테스트 2개는 별도다. 전체 앱의 모든 검사를 최종 코드에서 새로 실행했다는 뜻이나 PR 전체의 새로운 독립 승인으로 표현하지 않는다. [회귀 집계](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/results/candidate-validation-20261031/final-regression-summary.json), [경로별 검증 범위와 남은 공백](https://github.com/0Chord/coin-exchange/blob/3d1248dd76b514a34577272d65c22d961a437dfd/engineering/results/pr-publish-20261031/verification-map.md)

분할 후 각 PR의 새 컴파일·검사·CI 결과는 해당 PR에서 별도로 기록한다. 이 문서의 과거 성공을 현재 CI 성공으로 대체하지 않는다. #142의 HTTP 진단 범위와 남은 운영 검증도 별도로 남는다.

## Phase 3 실제 HTTP 측정 · 2026-11-29

Phase 3 통합 `29ec3012`에서 현재 통합형 노드와 분리형 제품 WAS의 HTTP 주문을 실행했다. 같은 Mac의 Apple M1 Pro 8코어·16GiB, Corretto 25.0.2 환경이다. 각 구성의 Aeron 멤버는 시험 JVM 안에서 별도 UDP 포트·Archive 경로를 사용했고, Archive·카탈로그·Consensus의 실제 저장 동기화 수준은 `2/2/2`였다. 두 구성 모두 로컬 과반 모드다. 분리형의 PostgreSQL은 Docker의 PostgreSQL 16을 사용했다.

동일한 한 마켓에서 매도 잔량을 먼저 올리고 매수 사용자 8명으로 예열 200건을 보냈다. 회차마다 50·200·1,000건/s를 순서대로 각 2,000건씩 비동기 HTTP로 전송했다. 회차 사이에는 접수된 체결을 정산한 뒤 다음 부하를 시작했다. HTTP 접수·엔진 정산 TPS는 각 부하 창 안에서 확인한 건수다. 지연은 HTTP 전송 시작부터 응답 또는 자금 엔진 적용 순번을 읽은 시점까지다. 정산 지연에는 10ms 간격의 순번 조회와 그 응답 시간이 포함된다.

| 구성 | 입력 목표/s | 접수 / 정산 TPS | 접수 p95 / p99 (ms) | 정산 p95 / p99 (ms) | 최종 정산 / 429 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 통합 3노드 | 50 | 50.0 / 50.0 | 19.6 / 24.6 | 50.9 / 56.7 | 2,000 / 0 |
| 통합 3노드 | 200 | 199.7 / 199.2 | 18.0 / 20.7 | 52.6 / 57.4 | 2,000 / 0 |
| 통합 3노드 | 1,000 | 993.0 / 974.5 | 18.1 / 20.2 | 51.6 / 55.5 | 2,000 / 0 |
| 분리 3+3 · PostgreSQL 반영 끔 | 50 | 50.0 / 49.9 | 30.1 / 40.8 | 98.6 / 115.5 | 2,000 / 0 |
| 분리 3+3 · PostgreSQL 반영 끔 | 200 | 199.6 / 198.7 | 35.5 / 90.8 | 113.3 / 197.9 | 2,000 / 0 |
| 분리 3+3 · PostgreSQL 반영 끔 | 1,000 | 605.5 / 349.5 | 30.5 / 36.2 | 1,391.8 / 1,411.7 | 1,219 / 781 |
| 분리 3+3 · PostgreSQL 반영 켬 | 50 | 50.0 / 49.9 | 30.7 / 58.0 | 99.5 / 153.6 | 2,000 / 0 |
| 분리 3+3 · PostgreSQL 반영 켬 | 200 | 199.6 / 198.2 | 41.5 / 69.4 | 156.0 / 199.9 | 2,000 / 0 |
| 분리 3+3 · PostgreSQL 반영 켬 | 1,000 | 600.5 / 340.5 | 29.5 / 34.3 | 1,423.0 / 1,455.9 | 1,209 / 791 |

모든 구간에서 예정 요청은 모두 전송됐다. `202` 응답을 받은 주문은 모두 정산됐고, 거절은 분리형 1,000건/s 구간의 `429`였다. 분리형은 이 구성의 주문·결과 대기 한도 512건에서 조회 반영을 끈 경우에도 거절이 발생했다. 두 분리형의 처리량 차이는 단회 관측이다.

통합형은 예열을 포함한 6,200건의 정산과 세 사본의 잔고·예약·수수료·상태 지문 일치를 확인했다. 분리형에서 PostgreSQL 반영을 켠 실행은 예열 포함 정산 5,409건, 원장 순번 10,828까지 따라잡아 체결 ID 유일성, 잔고·예약·수수료가 일치했다. 반영을 껐다 사후에 켠 첫 실행은 엔진 정산 5,419건을 모두 확인했으며 PostgreSQL 잔고 적용이 사후 감사 기한 90초를 넘겼다. 사후 감사만 별도 기한으로 두고 같은 2,000건 입력을 다시 실행했다. 초당 1,000건 입력에서 정산 347.0 TPS, 정산 관측 p99 1,425.5 ms, 최종 정산 1,230건과 429 응답 770건을 확인했다. 사후 조회 서버를 시작한 뒤 158.520초에 PostgreSQL에서 예열 포함 정산 5,430건과 원장 순번 10,870을 확인했다. 이어 체결 ID 중복 여부와 잔고·수수료를 대사했다. 거래 부하 창에서 PostgreSQL 반영을 켰을 때에도 DB의 조회 저장 시각은 엔진 정산 지연 샘플에 포함하지 않았다.

같은 장비에서 예열 200건과 부하율별 200건으로 세 구성을 다시 검증했다. 세 시험 모두 800건씩 정산했다. 분리형은 양쪽 모두 PostgreSQL 정산 800건과 원장 순번 1,610, 잔고·수수료가 일치했다. PostgreSQL 동시 반영 구성에서는 마지막 엔진 정산을 확인했을 때 DB에 326건이 저장돼 있었고, 이후 800건까지 따라잡았다. 재검증 3건에서 실패·건너뜀은 없고, 테스트 코드 스타일 검사도 통과했다.

### 측정과 남은 검증

로컬 부하 도구는 통합형의 테스트 전용 HTTP 연결과 분리형의 제품 WAS를 사용했다. HTTP 동시 요청은 최대 256건이었다. 이 문서에 측정 결과를 기록했으며, CI에서는 별도로 추가한 #81 기능 테스트를 실행한다. 로컬 부하 도구에서 실행한 테스트는 부하율별 2,000건의 첫 측정, 부하율별 200건의 대사 재검증, 반영을 끈 분리형의 2,000건 재측정이다.

- [#141](https://github.com/0Chord/coin-exchange/issues/141)은 같은 Mac의 VM 복구 확인까지 완료했고, 별도 물리 호스트와 독립 디스크에서 재해 복구를 검증해야 한다.
- [#142](https://github.com/0Chord/coin-exchange/issues/142)의 독립 컨테이너 반복 측정과 구간별 계측은 남아 있다.
- [#143](https://github.com/0Chord/coin-exchange/issues/143)의 동일 외부 저장 조건과 BTC 집중·SUI 동시 부하 비교는 남아 있다. 현재 외부 보호 위치는 자금과 단일 매칭 담당을 한 쌍으로 저장한다.
