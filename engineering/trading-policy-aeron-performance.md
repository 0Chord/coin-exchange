# GTC 주문 정산 5만 건/초 재현 결과

2026년 12월 17일에 5분씩 18회 측정했다. **당시의 54,379건/초는 이번에 재현되지 않았다.** 기존 Docker 이미지의 최고 기록은 38,287건/초였고, 현재 빌드의 최고 기록은 고정 정책 42,968건/초, 동적 정책 17,395건/초였다.

**같은 빌드에서 정책을 발행한 뒤 정산 처리량의 중앙값이 39,480건/초에서 16,599건/초로 58.0% 낮아졌다.** 세 조건의 순서를 바꿔 총 여섯 묶음을 실행했다. 같은 묶음 안에서 비교한 하락률은 53.6~60.9%였다.

## 접수와 정산

괄호는 5분 평균 정산 처리량의 최솟값과 최댓값이다. 접수와 정산의 지연시간은 ms 단위이며 각 실행의 백분위 상한을 모아 중앙값을 구했다. 12월 1일 수치는 당시 단일 실행이다.

| 실행 조건 | 접수/초 | 접수 p95 | 접수 p99 | 정산/초 | 정산 p95 | 정산 p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 12월 1일 기록 | 54,382 | 10.5 | 14.6 | 54,379 | 30.0 | 36.5 |
| 같은 이미지 재실행 | 34,285 | 20.20 | 40.60 | 34,282 (18,856~38,287) | 66.90 | 126.35 |
| 현재 빌드, 고정 정책 | 39,483 | 19.25 | 35.80 | 39,480 (24,584~42,968) | 57.35 | 99.60 |
| 현재 빌드, 동적 정책 | 16,601 | 46.00 | 89.05 | 16,599 (11,413~17,395) | 133.90 | 239.65 |

[회차별 건수와 지연시간](results/trading-policy-aeron-2026-12-17.csv)에 분별 정산량, 재시도, 마감 후 처리량과 토큰 재전송 결과를 남겼다. 아래 단위는 정산 건/초다.

| 순서 | 실행 순서 | 과거 이미지 | 현재 고정 | 현재 동적 | 고정 대비 동적 |
| ---: | --- | ---: | ---: | ---: | ---: |
| 1 | 과거 → 고정 → 동적 | 18,856 | 24,584 | 11,413 | −53.6% |
| 2 | 동적 → 고정 → 과거 | 38,287 | 40,528 | 16,381 | −59.6% |
| 3 | 고정 → 동적 → 과거 | 31,412 | 38,403 | 17,395 | −54.7% |
| 4 | 과거 → 동적 → 고정 | 32,201 | 38,431 | 17,269 | −55.1% |
| 5 | 동적 → 과거 → 고정 | 36,364 | 41,613 | 16,399 | −60.6% |
| 6 | 고정 → 과거 → 동적 | 37,757 | 42,968 | 16,799 | −60.9% |

[단일 JVM 측정](trading-policy-performance.md)은 매도와 매수를 번갈아 넣어 한 체결에 주문 결과가 두 건 발생한다. 여기서는 대기 중인 매도 주문과 체결한 매수 한 건의 정산을 한 건으로 센다. 부하 방식과 측정 대상이 달라 두 시험의 수치를 직접 비교할 수 없다.

## 과거 수치와 비교할 때의 한계

[당시 원자료](results/settlement-throughput-226/published/sustained-small-ingress-clean-300s-226.json.gz)의 측정창 안에서 끝난 주문은 16,313,651건이다. 300으로 나누면 54,378.84건/초다. 마감 뒤 정산한 1,152건은 여기에 들어가지 않는다.

보관한 백업에서 그때의 Docker 이미지를 복원했다. 이미지 ID, JVM, 노드별 실행물과 스키마 해시, 리더 위치, 저장 동기화 수준, CPU와 메모리 한도, 예열량과 부하 옵션을 대조했다. 당시의 호스트는 Docker를 재시작한 직후였다. 이번에는 사용 중인 다른 컨테이너 18개를 유지했고 Docker를 재시작하지 않았다.

과거 기록에서 측정 중 호스트의 스왑아웃 증가량은 0이었다. 같은 이미지를 다시 돌린 여섯 회는 표본 구간별 초당 스왑아웃 증가량 중앙값이 188페이지였다. 다른 프로세스를 포함한 Mac 전체 값이다. 호스트 상태가 달랐으므로 과거와의 차이 중 코드나 스왑이 각각 얼마를 설명하는지는 확정할 수 없다. 현재 두 조건의 격차는 같은 이미지로 비교했다.

## 전송 최적화 전 두 경로의 제약

1. **접수 응답**. [기존 묶음 응답](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/order/AdmissionReplyBatchCodec.kt#L49-L60)은 주문에 고정한 정책 정보를 담지 못했다. 이 정보가 있는 접수증이 하나라도 들어가면 [건별 응답으로 전환했다](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitAdmissionBatch.kt#L95-L99). 주문을 묶어 접수하는 기능은 켜져 있다. 정산 순번이 함께 온 응답 수를 접수 묶음 100개당 환산하면 고정은 100건, 동적은 5.87건이었다. 클라이언트는 최근 순번 갱신이 없으면 [진행 상태를 별도로 묻는다](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/MarketOrderComparisonTool.kt#L928).
2. **매칭 결과**. 주문별 정책이 있으면 [기존 GTC 전용 형식을 사용할 수 없었다](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/result/SparseOrderOrigin.kt#L58-L74). [결과 전송기](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/delivery/results/ResultBatchEncoder.kt#L42)는 최대 96건을 담는 전용 형식을 먼저 시도하고, 쓸 수 없으면 최대 64건의 일반 형식을 쓴다. 동적 정책 6회에서 전용 형식은 0건이었지만 일반 LZ4 압축으로 보낸 프레임은 683,133건이었다.

| 관측값의 중앙값 | 고정 정책 | 동적 정책 |
| --- | ---: | ---: |
| GTC 전용 프레임 비율 | 76.46% | 0% |
| 체결 1,000건당 결과 프레임 | 15.96개 | 22.74개 |
| 체결당 자금 로그 위치 증가량 | 70.12 B | 183.54 B |
| 체결당 매칭 로그 위치 증가량 | 40.97 B | 116.06 B |
| 부하 클라이언트 CPU 시간 / 주문 | 6.53µs | 19.17µs |

프레임과 로그 위치는 예열부터 마지막 정산까지 집계했다. 자금과 매칭 리더의 마지막 로그 위치를 합해 전체 체결 수로 나누면 고정 111.09 B, 동적 299.61 B로 약 2.70배다. 이 값에는 제어 메시지와 정렬용 여백이 포함될 수 있다. 네트워크 전송량이나 물리 디스크에 기록한 바이트를 직접 계측한 값은 아니다. 클라이언트 CPU 시간에는 접수증의 정책 정보 검증도 들어간다.

## 별도 CPU 진단

각 조건에서 25만 건 예열 후 90초간 부하를 줬다. 클라이언트와 두 리더에서 Java Flight Recorder로 각각 32초간 실행 중인 호출 스택을 표본 조사했다. 진단 실행은 조건별 1회이며 18회 처리량 통계에 넣지 않았다.

| JVM과 호출 경로 | 고정 정책 표본 | 동적 정책 표본 |
| --- | ---: | ---: |
| 자금 리더, [주문과 정책의 지문 생성 및 검증](../domain-trading/src/main/kotlin/com/exchange/core/trading/policy/PolicyOrigin.kt#L20) | 0 / 2,038 | 335 / 2,327 |
| 자금 리더, [접수 등 응답 인코딩](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/order/OrderReplyCodec.kt#L24) | 38 / 2,038 | 186 / 2,327 |
| 자금 리더, [매칭 결과 변환](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/result/ResultMapper.kt#L62) | 54 / 2,038 | 287 / 2,327 |
| 매칭 리더, 주문과 정책의 지문 검증 | 0 / 1,709 | 123 / 1,764 |
| 클라이언트, [응답 디코딩](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/order/OrderReplyCodec.kt#L86) | 81 / 371 | 305 / 543 |

분모는 해당 JVM의 전체 실행 표본, 분자는 메서드가 호출 스택에 포함된 표본이다. 한 표본에 여러 메서드가 보일 수 있다. 같은 이름의 오버로드는 합쳐 계산했다. 호출 횟수나 처리량 하락 기여율을 뜻하지 않는다.

두 조건 모두 클라이언트의 2코어 할당량 제한으로 멈춘 시간은 없었다. 약 40초간 사용한 CPU는 평균 0.30코어와 0.41코어였다. 자금 리더가 속한 컨테이너에서 실행 가능한 스레드가 하나라도 CPU를 기다린 시간 비율은 30.1%와 33.8%, I/O 대기는 0.01% 미만이었다. 이 진단에서는 CPU 경쟁이 관찰됐으며, 고정과 동적 사이에 전송 처리와 정책 검증에 쓰는 작업량도 달랐다. 58%의 하락을 한 원인으로 설명할 근거는 없다.

이 측정에서는 제품 전송 형식과 검증 규칙을 바꾸지 않았다. [후속 비교](trading-policy-wire-performance.md)에서는 주문별 정책을 고정한 채 접수 응답 묶음과 GTC 결과 축약을 차례로 적용했다. 두 실험은 각각 같은 시기에 다시 실행한 대조군을 기준으로 읽어야 한다.

## 측정 조건

[12월 1일 시험](settlement-throughput-performance-226.md)의 BTC-USDT 단일 마켓 지정가 매수 시나리오를 썼다. 매도 주문 하나를 미리 올리고 16개 계정이 수량 1씩 매수한다. 매수 한 건마다 체결과 정산이 한 번씩 발생한다. 체결가는 100 USDT, 매수와 매도 수수료는 각각 1 USDT다.

- Mac 한 대의 Docker Desktop에서 자금 3노드와 매칭 3노드를 띄웠다. 각 그룹의 리더는 funds1과 matching2로 맞췄다. 여섯 노드에서 JDK 25.0.4.1과 세 저장 설정 `[2, 2, 2]`를 대조했다. Docker에 8개 vCPU를 할당하고 시험 프로세스는 CPU 0~6을 사용했다. 부하 클라이언트는 최대 2코어다.
- 부하 클라이언트가 Aeron으로 직접 주문을 보냈다. 자금 엔진의 대기 한도는 1,024건이며 응답을 기다리는 128건을 더해 클라이언트 상한은 1,152건이다. 75만 건을 예열한 뒤 **300초 안에 클라이언트가 정산 완료를 관측한 주문 수**를 300으로 나눴다. 마감 뒤에 끝난 주문은 잔고 검산에만 넣었다. p95와 p99는 주문을 만든 시점부터 접수 응답이나 정산 순번을 관측할 때까지 잰 0.1ms 단위 히스토그램의 상한이다.
- 세 조건을 한 묶음으로, 여섯 가지 순서로 한 번씩 실행했다. 매번 새 클러스터를 띄웠다. 매수 요청 전 리더 배치가 달랐거나 기동이 실패한 시도는 정리한 뒤 다시 시작했다. HTTP 요청, Kafka 발행, PostgreSQL 반영은 이 시험에 포함되지 않는다.
- [현재 시험 도구](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/MarketOrderComparisonTool.kt)에서 두 정책 모두 같은 마켓, 수수료, 계정과 주문을 사용했다. 동적 조건은 [서명한 버전 1 정책](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/ComparisonPolicy.kt)을 부하 전에 한 번 적용했다. 접수 당시 정책을 주문에 고정하고 매칭과 정산까지 전달한다. 실행 중 정책 변경, 회원별 등급 교체, RDB에서 정책을 읽어 발행하는 비용은 측정하지 않았다.

## 잔고와 원장 검증

매수자가 낸 101 USDT 중 매도자에게 99, 수수료 계정에 2가 들어가야 한다. 매수자의 BTC가 1 늘면 매도자의 예약 수량은 1 줄어야 한다. 매도 주문의 미체결 잔량만 예약된 채 남아야 한다. 예열과 종료 후 정산을 포함한 모든 주문에 이 계산을 적용해 자금 3개 사본의 잔고와 매칭 3개 사본의 주문장을 대조했다.

현재 빌드는 매 주문의 접수증을 검사했다. 고정 정책은 정책 표식이 없어야 하고 동적 정책은 버전, 정책과 구성의 해시, 마켓과 회원 변경 번호, 기본 등급이 일치해야 한다. 같은 토큰을 다시 보낸 뒤에도 추가 체결이나 차감이 없어야 한다. 확인 응답(ACK) 뒤 폐기된 토큰은 `RETIRED_UNAVAILABLE`이 돌아와야 한다.

현재 빌드에서는 측정이 끝난 뒤 [자금 리더의 Archive를 다시 읽어](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/ComparisonLedgerAudit.kt) 캡처한 로그 위치까지 원장을 재구성했다. 각 거래의 자산별 차변과 대변, 순번, 계정별 누적액을 검사했다. 총 체결 수를 N이라 하면 시작 잔고 17건, 매도와 매수 예약 N+1건, 정산 N건으로 원장 기록은 2N+18건이다. 예전 이미지는 새 감사 도구를 넣지 않고 그 안의 잔고, 수수료, 순번과 재전송 검사를 사용했다.

18회에서 최초 발행한 155,137,739건 중 155,117,419건이 300초 안에 정산됐고 20,320건은 마감 후 정산됐다. 최종 미정산은 0건이었다. 예전 이미지 5회차에서 마감 전에 만들었으나 한 번도 발행하지 못한 32건은 제출 건수에 포함하지 않았다. 재전송 시험 18회에서 기존 토큰은 ACK 전 `ACCEPTED`, ACK 후 `RETIRED_UNAVAILABLE`이었다.

| 6회 합산 | 최초 발행 | 마감 뒤 정산 | 용량 부족 재시도 응답 | 전송 역압력 | 진행 조회 250ms 초과 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 예전 이미지 | 58,469,818 | 6,912 | 7,653,870 | 2,526 | 58 |
| 현재 고정 | 67,964,425 | 6,496 | 6,589,836 | 2,862 | 16 |
| 현재 동적 | 28,703,496 | 6,912 | 2,515,110 | 1,418 | 84 |

용량 부족 응답은 같은 주문으로 재시도했고, 진행 조회가 늦은 경우에는 순번을 다시 조회했다. 이 횟수를 추가 주문이나 실패한 거래로 세지 않았다. 현재 빌드 12회에서 예열과 선행 매도까지 합친 접수증 105,667,933건, 원장 기록 211,336,058건을 검산했다.

첫 동적 정책 실행 도중 호스트 앱이 업데이트됐다. Docker 안의 측정은 300초를 마쳤다. 기존 컨테이너 6개의 ID와 시작 시각, 재시작 횟수 0, 부트 ID, 리더와 캡처 결과를 확인한 뒤 원장 대조만 이어서 실행했다. 이 회차를 통계에 포함했다. 호스트 표본 일부가 비었고 종료 시점의 시스템 카운터는 늦게 수집했다.

## 추가 확인

정책의 활성화와 수명 주기, 주문과 매칭 결과의 전송 형식을 다루는 테스트 127개를 다시 실행해 실패나 건너뛴 사례가 없었다. 정상 자료의 사본에서 원장 금액, 누락된 접수증, 중복 정산, 사본별 잔고 등 16가지 오류를 만들자 검산기가 모두 거부했다. 잘못된 실행 옵션 9가지도 컨테이너를 만들기 전에 거부했다. 전체 저장소의 테스트나 장애 전환 시험은 이 측정에 포함하지 않았다.

## 실행물과 재측정

| 구분 | Docker 이미지 ID |
| --- | --- |
| 12월 1일 원본과 이번 복원본 | `sha256:1bf76f11f256d2a73c83bfd9b1bd1bd4c084418d12027fc58e80f95a122de841` |
| 현재 고정과 동적 공통 | `sha256:f1a7fd957514e114bbb6f8cca1436ad25a0daf94b6f3bc8ae6d1b11633de4269` |

현재 빌드는 `3560d256` 위에 동적 정책과 최적화 변경이 적용된 작업 폴더에서 만들었다. 커밋만 체크아웃하면 같은 실행물이 나오지 않는다. 예전 이미지의 Kotlin 부하 도구는 당시 기록과 SHA-256이 일치했다. Docker를 제어하는 Python 스크립트는 당시 지문과 일치하는 사본을 찾지 못해 `a73d5914`의 도구를 썼다. 현재 빌드와 과거 이미지 2회차부터는 주문을 넣기 전에 리더가 다른 상태가 2초 넘게 지속되면 조기 종료하도록 했다. 정식 측정에 앞서 과거 이미지가 기동에 실패한 한 번과 예비 시험 두 번은 주문을 보내기 전에 끝났다.

아래는 현재 빌드로 두 조건을 한 번씩 실행하는 예다. 두 조건에는 하나의 이미지를 쓰고 결과는 서로 다른 경로에 저장한다. 첫 시작에 리더가 맞지 않으면 원인을 확인한 뒤 새 결과 경로로 다시 실행한다. `--warmup-timeout`은 예열 대기 한도이며 측정은 300초로 고정한다. 원장 대조는 부하를 멈춘 뒤 진행한다.

```bash
cd /Users/0chord/Desktop/exchange-core
set -e
./gradlew --max-workers=2 :app-api:stageFundingVerificationRuntime :app-api:ktlintCheck :app-api:verifyCiTestPartition
run_id=$(date -u +%Y%m%d%H%M%S)-$$
image=exchange-policy-check:$run_id
sed 's/^FROM amazoncorretto:25$/FROM amazoncorretto@sha256:769a8f4f7e400098cf4eea22ed56e5690527346044c17dfcc7f6b4c42e105a78/' \
  app-api/src/test/docker/aeron-order-delivery/Dockerfile |
  docker build --pull=false -t "$image" -f - app-api/build/aeron-verification
for policy in static published; do
  python3 app-api/src/test/scripts/market-order-comparison.py \
    --root "$PWD" --image "$image" --label "check-$run_id-$policy" --kind GTC \
    --policy-mode "$policy" --audit-policy-ledger --warmup-orders 750000 --warmup-timeout 600 \
    --duration-seconds 300 --admission-batch --batch-admission-replies --admission-settlement-progress \
    --producer-idle-backoff --pending-response-headroom 128 --historical-jvm-gc --funds-heap-mib 384 \
    --result-compression --compact-results --dispatch-compression --direct-result-reads \
    --order-read-entries 256 --result-read-entries 96 --order-in-flight-entries 768 \
    --result-in-flight-entries 768 --funds-fragment-limit 24 --node-cpus 0 --client-cpus 2 \
    --cpu-set 0-6 --records-storage bind --shm-mib 640
done
docker image rm "$image"
```
