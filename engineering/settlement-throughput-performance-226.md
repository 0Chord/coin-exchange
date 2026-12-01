# 정산 처리량 조사·개선 기록 #226

최종 빌드가 **5분 평균 54,379 정산 TPS**를 기록했다. 300초 안에 16,313,651건을 정산했으며 1분 단위 다섯 구간도 모두 5만 TPS를 넘었다. 정산 p95/p99는 30.0/36.5ms다. 자금·매칭 각 3노드, Archive·Catalog·Consensus 동기화 수준 2, 미정산 한도 1,024건을 유지했다. 초기 수치는 [비교 집계](results/settlement-throughput-226/published/comparison.json), 시간제 측정은 [지속 측정 목록](results/settlement-throughput-226/published/sustained-runs.json)에 기록했다.

작업 브랜치는 `refactor/market-plan-validation/226`, 기준 통합 커밋은 `ec235cc800f15f0267160801892848ef8f3a6485`다.

## 지속 측정

단일 마켓 지정가 주문을 Aeron에 직접 보내고, 자금·매칭 각 3노드에서 Archive·Catalog·Consensus 동기화 수준 2를 유지했다. 아래 처리량은 정해진 측정창 안에서 관측한 자금 정산 건수를 측정 시간으로 나눈 값이다. 창이 닫힌 뒤 완료된 건수는 처리량에서 제외했다.

| 측정 | 정산 TPS | 정산 p95 / p99 | 검증 |
| --- | ---: | ---: | --- |
| 20초 · 접수 응답 묶음과 결과 형식 압축 | 29,534 | 51.5 / 80.1ms | 전량 정산, 여섯 사본 확인 |
| 30초 · 주문 전송 압축과 credit 768 | 42,028 | 36.9 / 48.4ms | 전량 정산, 여섯 사본 확인 |
| 45초 · credit 1,024 | 41,989 | p99 57.1ms | 전량 정산, 여섯 사본 확인 |
| 30초 · 주문 묶음 읽기 256건, 자금 poll 24건 | 46,429 | 33.1 / 41.2ms | 전량 정산, 여섯 사본 확인 |
| 300초 · 직전 방식, 접수 미응답 128건 추가 허용 | 39,559 | 52.3 / 92.1ms | 측정 완료, 부하 뒤 검증 실패 |
| 45초 · 정산 순번을 접수 응답에 포함, 자금 힙 384 MiB, 공유 메모리 640 MiB | 49,398 | 34.5 / 45.3ms | 전량 정산, 여섯 사본과 재전송 확인 |
| 300초 · 정산 순번이 전진하는 동안 별도 조회 생략 | 45,313 | 42.8 / 69.9ms | 전량 정산, 여섯 사본과 재전송 확인 |
| 60초 · 주문 수신 term 1 MiB와 자금 정산 할당 축소, bind | 42,989 | 43.8 / 72.6ms | 전량 정산, 여섯 사본과 재전송 확인 |
| 60초 · 같은 실행물, 여섯 노드 Docker volume | 43,183 | 36.8 / 48.2ms | 전량 정산, 여섯 사본과 재전송 확인 |
| 300초 · 같은 실행물, 시험 파일 회수 후 bind 재측정 | **54,379** | **30.0 / 36.5ms** | 전량 정산, 여섯 사본과 재전송 확인 |

행 사이에는 저장 방식, 예열, JVM 스케줄링 옵션도 달라져 개별 변경의 기여량은 비교할 수 없다. 첫 300초 회차는 11,867,735건을 측정창 내 정산했고 마지막 1,152건은 창 종료 뒤 정산했다. 분별 정산은 43,900 → 40,757 → 38,087 → 35,491 → 39,559 TPS였다. 이후 자금 리더에서 48 MiB Aeron 이미지 생성에 실패했고, 남은 다섯 사본은 최종 순번에 도달했다. 당시 `/dev/shm` 여유는 약 38 MiB였다. 이 저장 오류는 측정 뒤 검증 중 발생했으며 4분째 처리량 하락의 단일 원인은 확인되지 않았다. [5분 측정과 실패 근거](results/settlement-throughput-226/published/sustained-folded-300s-226.json.gz)

45초 회차는 정산 순번을 포함한 접수 응답 묶음 76,758개를 받았고 별도 정산 조회 요청은 초당 159.2건이었다. 측정창 내 2,222,916건, 측정창 뒤 1,152건을 정산했다. 자금 엔진의 미정산 한도는 그대로 1,024건이고, 부하 발생기는 응답을 기다리는 주문까지 1,152건을 추적했다. 세 자금·세 매칭 사본의 적용 순번, 자금 잔고·예약·수수료와 동일 토큰 재전송을 대조했다. [45초 근거](results/settlement-throughput-226/published/sustained-progress-heap384-45s-226.json.gz)

두 번째 300초 회차는 13,593,908건을 측정창 내 정산했고, 최종 접수 13,595,060건을 전량 정산했다. 분별 정산은 48,882 → 41,474 → 47,654 → 42,554 → 46,000 TPS다. 접수는 45,316 TPS, 접수 p95/p99는 14.0/23.5ms였다. 정산 순번이 들어 있는 응답은 묶음 471,721개, 별도 조회 요청은 초당 90.1건이었다. 종료 후 세 자금·세 매칭 사본의 상태와 동일 토큰 재전송, 조회 및 전송 대기열, 컨테이너·볼륨 정리를 검증했다. [5분 측정과 자원 표본](results/settlement-throughput-226/published/sustained-progress-heap384-300s-226.json.gz)

자금 리더의 공유 메모리 사용량은 첫 15초 286 MiB에서 285초 484 MiB까지 늘었다. 약 210초 표본에서 자금 리더 cgroup의 768 MiB 상한 도달이 처음 관측됐고 285초 누적 상한 도달은 2,778회였다. OOM은 없었다. 2분째에는 상한 도달 전에 이미 정산률이 떨어졌고 호스트 스왑 쓰기도 관측됐다. 메모리 한도와 스왑이 각각 처리량에 기여한 정도는 이 회차에서 분리하지 못했다.

주문 연결의 최대 메시지 크기는 32 KiB이고 1 MiB term의 최대 페이로드는 세션 헤더를 포함해 128 KiB다. 주문 ingress만 1 MiB로 줄였다. 큰 업무 결과를 받을 수 있는 결과 연결의 16 MiB와 기존 클라이언트의 egress는 유지했다. 45초 경과를 기록한 표본의 자금 리더 공유 메모리는 약 341 MiB → 252 MiB였다. 단일 체결의 목록을 생략하고 정산 ID의 기존 바이트 표현을 유지하면서 임시 배열을 재사용했다. 같은 빌드의 60초 저장 방식 교차에서는 두 방식이 모두 4.3만 TPS 부근이었다. [bind 측정](results/settlement-throughput-226/published/sustained-small-ingress-60s-226.json.gz) · [volume 측정](results/settlement-throughput-226/published/sustained-small-ingress-volume-60s-226.json.gz)

호스트의 열린 파일 목록에서 이미 삭제한 시험용 Archive 세그먼트 792개의 파일 핸들이 남은 것을 확인했다. 해당 파일의 논리 크기 합은 12.375 GiB였다. 시험 종료 후 컨테이너가 모두 정리된 시점에 시험 전용 세그먼트를 비우고 기록 디렉터리를 삭제하도록 시험 스크립트를 바꿨다. 실행 중 Archive나 기존 개발 데이터에는 적용하지 않는다.

Docker를 같은 8 vCPU·10 GiB 설정으로 재시작했다. 이전 시험의 열린 세그먼트는 0개, 호스트 디스크 여유는 약 15 GiB 증가했다. 131초 뒤 같은 이미지와 bind 설정으로 재측정했다. 이전 60초 회차와 새 회차의 첫 60초 정산률은 각각 42,989와 53,512 TPS다. Docker 재시작은 파일 핸들과 VM 상태를 함께 바꾸므로 파일 핸들만의 기여는 따로 측정하지 않았다. 새 회차에서 시험 종료 뒤에도 VM이 파일 핸들 333개를 열고 있었지만, 시험 중단과 검증을 완료한 뒤 파일을 비우는 정리 단계로 해당 파일의 논리 크기 합은 0바이트였다.

| 최종 300초 측정 | TPS | p95 | p99 |
| --- | ---: | ---: | ---: |
| 접수 | 54,382 | 10.5ms | 14.6ms |
| 정산 | 54,379 | 30.0ms | 36.5ms |

분별 정산은 53,512 → 55,152 → 54,092 → 54,945 → 54,193 TPS다. 측정창 뒤 1,152건을 포함해 측정 구간에 제출한 16,314,803건을 전량 정산했다. 여섯 사본의 시작·종료 리더와 부트 ID가 같았고, 자금 리더의 메모리 피크는 약 713 MiB였다. 사본의 마지막 적용 순번, 잔고·예약·수수료와 동일 토큰 최초 결과, ACK 뒤 재전송을 대조했다. TPS는 HTTP·PostgreSQL 없이 단일 마켓 GTC를 Aeron에 직접 보낸 측정이다. [최종 300초 측정·재시작 전후·자원 표본](results/settlement-throughput-226/published/sustained-small-ingress-clean-300s-226.json.gz)

최종 실행물을 만든 소스에서 앱 코덱·클러스터 전송과 거래 도메인 회귀 274건, 실제 HTTP·PostgreSQL 주문 사례 3건을 통과했다. HTTP 사례는 지정가 주문의 후속 체결과 시장가 매수·매도다. Kotlin 형식 검사와 CI 테스트 분류 검사도 통과했다.

## 최종 실행 조건 재현

게시 브랜치의 체크아웃에서 JDK 25로 검증 실행물을 준비한다. 아래 명령은 기록한 최종 실행의 이미지 구성과 부하 옵션을 사용한다. Docker Desktop의 VM은 8 vCPU·10 GiB, 노드별 메모리 제한은 768 MiB였다. 측정의 포화 조건을 비교할 때는 다른 Docker 부하와 호스트의 파일 회수 상태도 함께 기록한다.

```sh
cd "$(git rev-parse --show-toplevel)"
./gradlew --no-daemon --max-workers=2 :app-api:stageFundingVerificationRuntime
docker build -f app-api/src/test/docker/aeron-order-delivery/Dockerfile \
  -t exchange-settlement:small-ingress-226 app-api/build/aeron-verification
python3 app-api/src/test/scripts/market-order-comparison.py \
  --root "$PWD" --image exchange-settlement:small-ingress-226 \
  --label repeat-300s --kind GTC --warmup-orders 750000 --duration-seconds 300 \
  --admission-batch --batch-admission-replies --admission-settlement-progress \
  --producer-idle-backoff --pending-response-headroom 128 \
  --historical-jvm-gc --funds-heap-mib 384 \
  --result-compression --compact-results --dispatch-compression --direct-result-reads \
  --order-read-entries 256 --result-read-entries 96 \
  --order-in-flight-entries 768 --result-in-flight-entries 768 --funds-fragment-limit 24 \
  --node-cpus 0 --client-cpus 2 --cpu-set 0-6 --records-storage bind --shm-mib 640
```

측정값과 원본 런타임 지문은 압축 근거에 보존했다. 압축 근거에는 호스트 파일 경로와 전체 Docker 검사 결과를 제외하고, 이미지 ID·측정 설정·복제본 상태·자원 표본을 남겼다. [지속 측정별 공개 파일 및 로컬 원본 SHA-256](results/settlement-throughput-226/published/sustained-runs.json)

## 왜 과거 결과와 바로 비교할 수 없는가

| 구분 | 과거 5분 기록 | 현재 처음 관측한 약 1천 TPS |
| --- | --- | --- |
| 실행물 | 별도 고정 Gradle 실행물, manifest `c40d3d4e…` | 통합 커밋 `ec235cc8`을 기준으로 만든 실행물 |
| 입력·결과 배치 | 입력 32건, 결과 최대 96건 | 단건 입력, 결과 기본 read/in-flight 8건 |
| 예열·측정 | 15초 예열 + 300초 측정 창 | 2천 건 예열 + 1만 건 고정 수량 |
| 자원·계측 | VM CPU 허용 범위 `0–6`, 호스트 bind 저장 | 초기 진단은 노드별 1 CPU·SHM 256 MiB·probe 사용 |
| 처리량 경계 | 측정 창 안에서 관측한 정산 건수의 하한 | 처음 전송 시도부터 마지막 정산 확인까지, drain 포함 |
| 발생기 한도 | 미정산 1,024건, 접수 미응답+미정산 1,152건 | 접수 미응답+미정산 합계 1,024건 |

과거 [원기록](results/split-3x3-aeron-20261123/README.md)은 300초 정산 15,404,883건과 종료 후 최종 접수·정산 15,406,387건 일치, Archive 독립 재생·스냅샷 대조를 남긴다. 기준 통합 커밋 `ec235`에는 과거 실행물의 입력 32건·결과 96건 경로가 그대로 들어 있지 않았다. 구형 로컬 소스 사본과의 차이 및 지문은 비교 집계에 기록했다. 정확한 `c40d…` 실행물은 확보하지 못했으므로 각 구현 차이의 기여율이나 전체 격차의 단일 원인을 확정할 수 없다.

## 공통 업무와 초기 고정 수량 측정 조건

- 자금 3노드·매칭 3노드를 각각 분리한 Docker 컨테이너로 실행하고, 여섯 노드 모두 Archive 데이터·카탈로그·Consensus 동기화 수준 `2/2/2`를 확인했다.
- Aeron 직접 입력부터 자금의 연속 정산 완료 순번까지 측정했다. HTTP·WAS·PostgreSQL은 이 측정에 포함하지 않았다.
- 매도 maker 한 계정에 매수 taker 16계정이 GTC 주문을 넣는다. 주문당 수량 1·가격 100·체결 1건이며, maker/taker 수수료는 각각 1%다.
- VM은 8 vCPU·명목 메모리 10 GiB, 노드별 메모리 제한 768 MiB·최대 heap 256 MiB다. 후반 유효 측정은 노드 CPU quota 해제·CPU 범위 `0–6`·발생기 2 CPU·SHM 512 MiB·volume 저장을 사용했다.
- 초기 고정 수량 측정의 발생기 전역 outstanding과 자금 엔진 미정산 한도는 1,024건이다. 아래 초기 TPS는 고정 주문 수를 종료 후 정산 확인까지 포함한 시간으로 나눈 값이다. 지연은 1ms 주기로 정산 순번을 관측한 상한이며 histogram 해상도는 0.1ms다.

## 단계별 유효 결과

초기 진단의 probe는 누적 계측이며 초기화·예열을 포함한다. JFR 실행도 별도 실행이므로, 다른 조건의 행을 같은 환경의 전후 개선율로 계산하지 않는다.

| 실행 label의 구분 | 예열/측정 건수 | 조건 | 정산 TPS | 정산 p95 / p99 |
| --- | ---: | --- | ---: | ---: |
| `stage-baseline` | 2천 / 1만 | 단건, 결과 8, 1 CPU, probe | 868.96 | 2327.3 / 2392.1ms |
| `stage-window128` | 2천 / 1만 | 결과 read 64·window 128, 1 CPU, probe | 1,616.04 | 873.4 / 913.7ms |
| `input32-quota1` | 2천 / 1만 | 입력 32 추가, 1 CPU, probe | 1,887.84 | 735.2 / 778.4ms |
| `input32-noquota` | 2천 / 1만 | 위 조건에서 노드 CPU quota 해제 | 2,179.90 | 597.9 / 617.9ms |
| `original-8-steady` | 1만 / 5만 | 단건·결과 8, quota 해제, SHM 256, probe 끔 | 1,406.36 | 997.8 / 1680.6ms |
| `codec-128-steady` | 1만 / 5만 | 입력 32·압축·결과 64/128, SHM 256 | 6,863.07 | 208.7 / 303.0ms |
| `generic-512-warm50k` | 5만 / 20만 | 위 codec, SHM 512 | 6,184.45 | 307.0 / 427.3ms |
| `native-512-warm50k` | 5만 / 20만 | 생성 protobuf 필수값 검사 사용, SHM 512 | 7,694.56 | 206.9 / 334.1ms |
| `pipeline64-verified` | 25만 / 50만 | 같은 실행물, 주문/결과 64/128·read 64, SHM 512 | 8,779.14 | 145.1 / 254.4ms |
| `pipeline512-verified` | 25만 / 50만 | 의미 검증 유지, 주문/결과 512/512·read 64, SHM 512 | **19,616.76** | **75.3 / 100.7ms** |

선택한 `pipeline512-verified`는 `pipeline-diag-226` 이미지로 실행했고 접수 19,639.82 TPS, 정산 측정 시간 25.4884초다. 기존 응답 body 의미 검증과 encoder 검사를 유지한 실행물이며 300초 지속 측정은 아니다. 같은 이미지·부하 도구·자원·예열·측정량에서 credit 두 설정만 바꾼 단회 관측의 TPS 비율은 2.23배다. 반복 측정의 분포나 일반적인 개선율로 확대하지 않는다. label에는 모두 `settlement-` 접두사와 `-226` 접미사가 붙는다. 위 각 유효 실행은 최종 접수=최종 정산, 여섯 사본의 잔고·예약·자산 보존·수수료·순번, 전송 보관 회수와 컨테이너·volume 정리를 확인했다. `codec-1024-steady` 6,968.44 TPS와 bind 저장 8,327.63 TPS도 집계에 남겼지만 단회 관측으로 window·저장 방식의 인과 효과를 확정하지 않는다.

## 남아 있던 구형 실행물의 별도 확인

과거 로컬 staging에서 남아 있던 제품 class·resource·jar 957개를 바꾸지 않고, 현재 GTC 부하 도구의 API 차이만 시험용 bridge로 연결했다. 이미지 제품 파일 957개의 해시가 원본과 같음을 확인했다. 이 실행물의 파일 목록 지문 `618bf91e…`는 과거 `c40d…`와 계산 규칙도 같지 않으며, 두 빌드의 동일성을 증명하지 못한다.

| 같은 잔존 실행물의 예열 / 측정 | 정산 TPS | 정산 p95 / p99 | 최종 결과 |
| --- | ---: | ---: | --- |
| 1만 / 5만 | 13,137.01 | 179.0 / 203.7ms | 총 6만 건의 금융 결과·정리 통과 |
| 25만 / 50만 | 38,984.19 | 37.4 / 56.7ms | 총 75만 건의 금융 결과·정리 통과 |

두 실행은 SHM 512 MiB·CPU 범위 `0–6`·노드 quota 해제·발생기 2 CPU·volume·동기화 `2/2/2`를 사용했다. 잔존 실행물의 결과 in-flight `32`는 **frame 수**이며, 현재 설정의 결과 **entry 수**와 다르다. 두 실행은 예열과 측정량이 다르고 관측치도 크게 달랐다. 차이를 특정 제품 변경의 효과로 해석하지 않는다. 이 결과도 과거 300초 51,349.61 TPS의 재현은 아니다.

## 이번 코드 변경과 유지한 경계

| 변경 | 줄인 작업 / 유지한 검사 |
| --- | --- |
| 공통 접수 배치 최대 32건 | GTC 여러 건을 한 입력에 담는다. 기존 개별 응답·중복·순번·상한 계약을 유지한다. |
| 불변 크기 증명 캐시 | 실행 중 바뀌지 않는 descriptor 기반 상계 증명을 반복하지 않는다. 실제 결과별 크기 상계와 보관 한도는 계속 검사한다. |
| split v2 중복 reflection 제거 | parser 전 원본 scan을 유지하고, 결과 필수 필드는 생성 protobuf의 `hasX`로 검사한다. v1의 재귀 known 검사는 유지한다. |
| 주문·결과 프레임 압축 | 선정한 프로필에서 주문 dispatch와 일반 결과 배치를 LZ4로 압축한다. 해제 후 원본 scan·필수값·버전 검사를 수행한다. 일반 결과는 최대 64건, 정해진 계약으로 복원할 수 있는 단일 체결 결과는 64건 또는 96건의 압축 표현을 선택할 수 있다. |
| 접수 응답 묶음과 정산 순번 | 선택한 접수 요청 형식에 응답을 묶고 자금 엔진이 확정한 정산 순번을 포함한다. 부하 발생기는 새 정산 순번이 전진할 때 별도 조회를 줄인다. |
| 확정 결과 직접 읽기 | 매칭 엔진이 적용한 결과는 상한을 둔 읽기 자료구조에서 전송기가 복사한다. 리더 세대와 순번을 다시 검증하고, 일반 조회 경로도 유지한다. |
| bounded body 직접 매핑 | 내부 직렬화·parsing 복사를 줄인다. 기존 decodeResponseBody 의미 검증·encoder 검사·중첩 본문 4,088바이트 제한과 공개 v3·unknown·필수값·correlation·control 검사는 유지한다. |
| 주문·결과 전송 credit | 주문 기본 64·결과 기본 8은 유지한다. 둘 다 선택 상한만 1,024로 늘리고 entry 단위로 차감한다. 주문 frame은 가용 credit과 codec 64건에 맞춘다. |

자금 전송 bytes 한도 512 KiB·결과 전송 4 MiB는 유지한다. 추가 압축 형식과 확장된 전송 범위는 명시적으로 설정한다. 기존 기본값과 legacy fingerprint 검사를 완화하지 않았다. 초기 64건 전송 단계의 [실행물·소스·검사 지문](results/settlement-throughput-226/published/pipeline-artifact-manifest.json)에 10개 suite 190건·실패/오류 0건을 기록했다. 해당 단계에 후속 중첩 응답 body 상한 회귀를 포함한 [검사](results/settlement-throughput-226/published/final-verification.json)는 **10개 suite 191건·실패/오류 0건**이다. 이 값들은 그 당시 스냅샷의 결과이고, 최종 실행물의 회귀 건수는 위에 별도로 기록했다.

## 제외·미해결 실행

| 실행 | 확인한 사실과 판정 |
| --- | --- |
| `codec-128-warm50k` | Mac의 13:06:15–13:08:58 절전 163초와 여섯 driver의 약 161초 keepalive 지연이 겹쳤다. 예열 미완료로 성능 비교에서 제외했다. |
| `codec-128-warm50k-valid` | SHM 256 MiB에서 새 50,335,744바이트 image log 할당이 실패했다(사용 가능 15,130,624바이트). phase 출력이 있어도 종료 상태·금융 검증을 완료하지 못했으므로 유효 TPS로 쓰지 않는다. |
| `pipeline-order64-result128` | 25만 건 예열이 120초 deadline 안에 끝나지 않았다. 실패 시 금융 상태를 확보하지 못한 **미해결 완료 부족**이며, 자금 손실이나 교착이 확인됐다는 뜻은 아니다. 같은 제품 실행물 지문의 후속 64/128 실행은 총 75만 건을 완료해 실패가 재현되지 않았지만 최초 원인은 미해결이다. |
| `pipeline-diag64` | 의도한 30초 진단 deadline에서 생성 121,407·접수 응답 121,341·정산 관측 120,383건이었다. 발생기 종료 뒤 생성된 121,407건 모두 정산됐고 여섯 노드의 pending·dispatch·result 보관이 비었다. timeout만으로 교착을 판단할 수 없다. |
| `pipeline-clean512-smoke` | 자금 리더가 예상 `funds1` 대신 `funds0`여서 부하 시작 전 거절됐다. 처리량 결과가 없다. |
| `pipeline-clean512-smoke2` | 금융·정리는 통과했고 11,910.66 TPS를 관측했지만, 임시 변경이 기존 decodeResponseBody의 중첩 4,088바이트 검사를 빠뜨렸다. 해당 의미 검증을 복구했으며 이 실행은 선택 성능 근거에서 제외한다. |

## 근거와 남은 확인

[초기 비교 집계](results/settlement-throughput-226/published/comparison.json)는 실행마다 실제 이미지 ID·시험 도구 지문·설정·CPU/SHM 조건·접수/정산·지연·정합성·정리 판정을 연결한다. 초기 시험의 로컬 원본과 구형 실행물 대조 파일은 집계에 지문을 남겼다. 시간제 시험은 선택한 근거 필드와 공개 파일 지문을 [지속 측정 목록](results/settlement-throughput-226/published/sustained-runs.json)에 연결했다.

최종 단일 마켓 Aeron 포화 시험이 300초 동안 5만 정산 TPS를 넘겼다. 반복 5분 회차의 변동폭, 여러 마켓, HTTP·PostgreSQL 포함 성능과 최종 1,631만 건 Archive 독립 재생은 이 수치의 검증 범위 밖이다.
