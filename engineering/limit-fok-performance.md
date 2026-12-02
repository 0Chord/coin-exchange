# 지정가 FOK 성능 측정

#230 구현을 같은 빌드의 지정가 GTC·IOC와 비교했다. MacBookPro18,3(M1 Pro, 8코어, 16 GiB) 한 대에서 Docker로 자금 3노드와 매칭 3노드를 실행했다. 자금 1번·매칭 2번을 리더로 고정했고, Archive·Catalog·Consensus의 동기화 수준은 모두 2였다. 자금의 미정산 한도는 1,024건이다.

Aeron에 직접 주문을 보냈다. 전량 체결 입력은 같은 가격과 수량으로 주문마다 상대 주문 하나에 체결된다. 부족 사례에선 3개를 요청하고, 지정가를 만족하는 상대 주문 하나의 잔량 2개가 계속 남는다. 표의 완료는 자금 엔진의 확정 순번을 부하 클라이언트가 관측한 시점 기준이다. 수량 부족의 완료는 예약금 반환이며 체결 건수는 0이다. TPS와 지연은 측정창 안에서 관측한 값이다. 최종 건수에는 창 이후 완료된 주문도 포함된다.

## 전송 개선 후

동일 원문의 FOK가 32건 이미 모이면 기존 접수 묶음에 실어 보낸다. 주문별 토큰과 처리 순서는 개별로 보존한다. 상대 주문 하나에 전량 체결된 FOK 결과는 기존 64·96건 압축 전송에 추가했다. 수량 부족과 상대 주문 여러 개에 체결된 결과는 일반 형식으로 보낸다. 접수 묶음은 Aeron에 직접 전송하는 경로에서 측정했고, HTTP 요청은 WAS의 기존 단건 접수 경로를 사용한다.

같은 최종 이미지에서 결과 조회 64건을 고정하고 단건 접수, 접수 묶음, FOK 결과 압축 순으로 켰다. 세 회차 모두 기존 일반 결과 압축과 자금·매칭 전송 배치를 유지했다. 최종 설정에서는 결과 조회 한도를 96건으로 맞춰 개선 전과 비교했다. 포화 회차마다 75,000건을 예열하고 20초를 측정했다. 저부하는 30,000건 예열 후 12초 동안 초당 100건을 입력했다.

| 실행 | 결과 조회 한도 | 접수 TPS | 완료 TPS | 접수 p95 / p99 (ms) | 완료 p95 / p99 (ms) | 최종 완료 건수 | 32건 접수 묶음 | 압축 FOK 결과 프레임 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 매수 · 단건 접수 | 64 | 23,989.05 | 23,941.05 | 25.1 / 33.3 | 70.5 / 86.3 | 479,973 | 0 | 0 |
| 매수 · 32건 접수 묶음 | 64 | 25,951.00 | 25,903.00 | 21.0 / 30.4 | 66.6 / 85.4 | 519,212 | 16,172 | 0 |
| 매수 · 접수 묶음과 결과 압축 | 64 | 41,879.75 | 41,838.15 | 13.4 / 20.4 | 44.6 / 66.2 | 837,915 | 25,911 | 13,820 |
| 매수 전량 · 최종 설정 | 96 | 43,975.45 | 43,924.25 | 13.0 / 20.9 | 42.0 / 62.7 | 879,637 | 27,279 | 9,924 |
| 매도 전량 · 최종 설정 | 96 | 43,983.90 | 43,932.70 | 13.1 / 20.0 | 42.6 / 59.6 | 879,806 | 27,264 | 9,917 |
| 매수 부족 · 최종 설정 | 96 | 32,101.75 | 32,079.35 | 17.9 / 25.2 | 54.1 / 69.7 | 642,739 | 20,045 | 0 |
| 매수 전량 · 100건/s | 96 | 100.00 | 99.92 | 3.2 / 4.1 | 10.0 / 13.0 | 1,200 | 0 | 318 |

결과 조회 64건을 고정한 대조에서는 접수 묶음만 켜면 정산 TPS가 23,941에서 25,903으로 8.2% 증가했다. 결과 압축을 켠 회차는 41,838 TPS를 기록했다. 개선 전과 동일한 96건 조건에서 FOK 매수 정산 TPS는 21,011.80에서 43,924.25, 매도는 25,406.95에서 43,932.70으로 늘었다. 포화 p99는 매수가 126.0ms에서 62.7ms, 매도가 78.6ms에서 59.6ms로 줄었다. 회차별 단시간 결과이며 장시간 용량과 HTTP 처리량은 별도 측정 범위다.

접수 묶음 수는 측정창 기준이다. 압축 프레임 수는 예열을 포함한 전체 실행에서 각 자금 노드가 관측한 횟수이며, 세 노드가 같은 개수를 기록했다. 저부하에서는 측정창에 1,199건이 정산됐고 이후 1건까지 완료했다. 측정창에 접수 묶음과 용량 제한 재시도는 없었다. 부족 회차에서 압축 FOK 결과와 체결은 0건이었다. 전체 일곱 회차에서 여섯 사본의 순번·잔고·예약·수수료·호가 잔량과 시험 리소스 정리를 확인했다.

관련 Gradle 테스트 191건이 통과했다. 실제 HTTP·PostgreSQL 회귀 8건, FOK 접수 묶음의 Archive 재생과 토큰 재전송, 자금 스냅샷 뒤 압축 FOK 결과 64건의 재생을 포함한다. 압축 결과 재생에서 분개 내용 해시와 잔고가 일치했고, 재전송은 중복으로 응답하며 원장 순번을 유지했다.

<details>
<summary>전송 개선 후 측정 근거</summary>

모든 회차의 이미지 ID는 `sha256:99a0e4a0885726e50a58f606a58cc4b7f01dfa6031eba10d255cb01d7defada8`다. 원본은 `app-api/build/reports/market-order-comparison` 아래에 있다.

| 회차 | evidence.json SHA-256 |
| --- | --- |
| `fok-230-transport-base64/limit_fok_buy-market2267384d42be8` | `15167beab1e1dabc0265a3d3d2ba647533ae12312ff912dac7dc58ddc0890ffd` |
| `fok-230-transport-admit64/limit_fok_buy-market226979186f7b7` | `406faa8cb36c8c6595ec1666b041383bf5167feba8bb53ac949440831fcbbfc3` |
| `fok-230-transport-compact64/limit_fok_buy-market226555de0369c` | `c79b02b13c2ca83b3e03b4c723f01a1c9ca16085edc9e508f50224d49d26ab82` |
| `fok-230-transport-final96/limit_fok_buy-market2268939568679` | `39160cfdea523df18a64ef81149a12ad3a8ce4c500b9a926938a050c70558384` |
| `fok-230-transport-final96/limit_fok_sell-market2266baa86a986` | `1a48b67c2a73430e9c7f56450382d93218fc1553c734183fab9dc97d9cd87857` |
| `fok-230-transport-final96/limit_fok_buy_insufficient-market22690a571db3a` | `044da8342ad0ffcba781cbdf9c47674d5a45ffc2e0b1cf829185ee8a63808d19` |
| `fok-230-transport-low96/limit_fok_buy-market226b918e363e9` | `ff617e10b8c7a70739cc9bc63dd707edcc15c6db99bed5b22d1df9b1e51b3539` |

</details>

## 개선 전 측정

### 포화 부하

회차마다 75,000건을 예열한 뒤 20초간 측정했다. 기존 32건 접수 묶음과 결과 압축을 켰다. GTC와 지정가 IOC는 이 형식을 썼고, 당시 FOK의 접수와 결과는 일반 형식을 사용했다. 자금과 매칭 사이의 배치 전송은 모든 회차에서 켰다.

| 주문 | 접수 TPS | 완료 TPS | 접수 p95 / p99 (ms) | 완료 p95 / p99 (ms) | 최종 완료 건수 | 32건 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| GTC 매수 전량 | 36,138.15 | 36,098.15 | 16.5 / 32.6 | 57.7 / 97.1 | 723,115 | 22,440 |
| IOC 매수 전량 | 41,721.95 | 41,689.95 | 14.2 / 22.7 | 43.5 / 74.8 | 834,951 | 25,845 |
| FOK 매수 전량 | 21,063.00 | 21,011.80 | 31.7 / 47.2 | 91.1 / 126.0 | 421,388 | 0 |
| FOK 매도 전량 | 25,450.15 | 25,406.95 | 23.7 / 32.5 | 65.7 / 78.6 | 509,291 | 0 |
| FOK 매수 부족 | 29,606.65 | 29,563.90 | 21.7 / 30.5 | 58.6 / 74.0 | 592,430 | 0 |

### 일반 전송 형식 대조

매수 IOC와 FOK에서 32건 접수 묶음·응답 묶음과 결과·전달 압축을 함께 껐다. 두 회차의 결과 읽기 한도는 64건이고 예열과 측정 시간은 위 포화 부하와 같다.

| 주문 | 접수 TPS | 완료 TPS | 접수 p95 / p99 (ms) | 완료 p95 / p99 (ms) | 최종 완료 건수 | 32건 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| IOC 매수 전량 | 14,836.20 | 14,795.45 | 46.1 / 73.2 | 128.4 / 203.2 | 297,061 | 0 |
| FOK 매수 전량 | 18,314.25 | 18,273.90 | 33.4 / 44.2 | 88.9 / 106.4 | 366,630 | 0 |

압축을 켠 측정에서 FOK 매수의 정산 TPS는 IOC보다 49.6% 낮았다. 일반 형식에서는 순서가 뒤집혔다. 매칭 계획 준비 시간과 함께 보면, 포화 부하의 큰 격차는 기존 접수 묶음과 압축을 활용하는 경로의 차이를 반영한다. 각 실행은 20초 한 회로, 옵션별 기여나 호스트 편차는 분리하지 않았다.

### 초당 100건

30,000건 예열 뒤 12초씩 실행했다. 세 회차 모두 측정창 안에 1,200건을 마쳤으며 용량 제한 재시도는 없었다. 아래 p99는 주문 유형별 단일 회차의 관측값이다.

| 주문 | 접수 TPS | 완료 TPS | 접수 p95 / p99 (ms) | 완료 p95 / p99 (ms) | 최종 완료 건수 | 32건 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| IOC 매수 전량 | 100.00 | 100.00 | 44.3 / 93.2 | 106.7 / 183.4 | 1,200 | 0 |
| FOK 매수 전량 | 100.00 | 100.00 | 3.3 / 8.8 | 10.4 / 20.2 | 1,200 | 0 |
| FOK 매수 부족 | 100.00 | 100.00 | 3.4 / 10.9 | 10.9 / 25.0 | 1,200 | 0 |

### JVM 매칭 계획 준비

고정 주문장에서 `prepareSubmitBounded`를 한 번 실행한 평균이다. 주문장 구성은 워밍업 전에 완료했다. JVM 2개에서 각각 1초씩 두 차례 예열하고 세 차례 측정했다. 전체 체결은 1개 또는 8개의 상대 주문을 읽고, 부족은 적격 주문 8개를 읽어도 9개를 채울 수 없는 경우다.

| 시나리오 | 평균 ± JMH 오차 (ns/op) | 객체 할당 (B/op) |
| --- | ---: | ---: |
| `GTC_FULL_1` | 51.0 ± 0.9 | 344.0 |
| `IOC_FULL_1` | 55.6 ± 0.8 | 416.0 |
| `FOK_FULL_1` | 57.3 ± 13.1 | 416.0 |
| `GTC_FULL_8` | 325.5 ± 107.7 | 1,648.0 |
| `IOC_FULL_8` | 307.6 ± 28.7 | 1,704.0 |
| `FOK_FULL_8` | 326.5 ± 82.0 | 1,704.0 |
| `FOK_SHORT_8` | 323.0 ± 41.7 | 1,608.0 |

전량 1건과 8건 모두 FOK와 IOC의 측정 오차가 겹친다. 부족 사례도 이미 읽은 호가마다 임시 체결 후보를 만들고 버리므로 계획 준비가 전량 체결과 비슷했다. 이 시험은 매칭 적용·과반 확정·자금 정산을 포함하지 않는다.

### 검증과 원본

클러스터 열 회차에서 발행한 주문의 최종 처리, 여섯 사본의 순번·잔고·예약·수수료·호가 잔량을 대조했다. 부족 회차에는 체결·수수료가 0이고 자금 반환 뒤 상대 잔량이 2개였다. 회차별 Docker 컨테이너·볼륨과 시험 Archive의 정리를 확인했다. HTTP·PostgreSQL, 복수 상대 체결의 클러스터 경로와 장시간 지속 부하는 측정 범위 밖이다.

클러스터 원본은 `app-api/build/reports/market-order-comparison`에 있다. 모든 회차는 이미지 `sha256:323a889c9c1046f70c4fdaee7ad85e1c927409600e67ea9d08c93032a364f369`와 컨테이너 JDK 25.0.4.1을 사용했다. 로컬 JDK 25.0.2에서 실행한 JMH 원본은 `benchmark-jmh/build/results/limit-fok-230/plan.json`이며 SHA-256은 `ca6ce16dfaca9a9a1f051a117ca6f6f3cd188ca244bda955eaef4f35a6750186`이다.

<details>
<summary>회차별 evidence.json 해시</summary>

| 회차 | SHA-256 |
| --- | --- |
| `fok-230-low/limit_fok_buy-market22616dc787594` | `5d14c8e7218e4108487567b147682ffdacfdaff815deea899c54082170f6119f` |
| `fok-230-low/limit_fok_buy_insufficient-market2261185bbda0b` | `74f4f3a775f17ee75336c107c95bb24ad48a8261667d4dd28493681c2a4d221d` |
| `fok-230-low/limit_ioc_buy-market226ca11620ee3` | `6a67a7fe30b9125ac8d5f777766492a53d7902ed8de08c7b8f9f1e663aee7383` |
| `fok-230-saturation/gtc-market226297bb6e3f4` | `4f7e015327d5324d5887efe1a6dc2d9e7e9e11b4fb1e87a2ef51ac558b9048af` |
| `fok-230-saturation/limit_fok_buy-market2261077826191` | `d0884ae55124325e7374ebcf29b34d8af5a1853ef0e869723698f9957ce87144` |
| `fok-230-saturation/limit_fok_buy_insufficient-market226b9035aeb4d` | `8f0b711bc4b2c2511334fba8ecbeff0fb23f72027934a00ceacce7c076f60e46` |
| `fok-230-saturation/limit_fok_sell-market22620ad5035d3` | `fe683b28975b703b4cd420930ae13ccc6b67f77f729e0e955a7e1a6b6e9e6db7` |
| `fok-230-saturation/limit_ioc_buy-market22684e904dc29` | `4bf7a5aef78003622b27e8390d9e596542d68ef1cb757fb68c377fd6ec46ed7a` |
| `fok-230-standard/limit_fok_buy-market22668ae46b23d` | `8f9c9cd7ac0a6f87a4edfcccd6bdd751054ef4b504b0c278f0ff304d1e53b195` |
| `fok-230-standard/limit_ioc_buy-market22672a23d9edc` | `262af3f4ea9a1bc972c22e158c487f9e5e4d93ad792ee8343407b0dd7a7514d2` |

</details>

## 개선 후 재현

Java 25와 Docker를 사용하는 작업 폴더의 루트에서 실행한다.

```sh
checkout="$(git rev-parse --show-toplevel)"
./gradlew -p "$checkout" --no-daemon --max-workers=3 \
  :app-api:stageFundingVerificationRuntime :benchmark-jmh:jmhJar
docker build -f "$checkout/app-api/src/test/docker/aeron-order-delivery/Dockerfile" \
  -t exchange-settlement:limit-fok-230-transport "$checkout/app-api/build/aeron-verification"

python3 "$checkout/app-api/src/test/scripts/market-order-comparison.py" \
  --root "$checkout" --image exchange-settlement:limit-fok-230-transport \
  --label fok-230-reproduce --kind LIMIT_FOK_BUY --warmup-orders 75000 --duration-seconds 20 \
  --producer-idle-backoff --pending-response-headroom 128 --progress-only-when-pending \
  --historical-jvm-gc --funds-heap-mib 384 --result-compression --dispatch-compression \
  --order-read-entries 256 --order-in-flight-entries 768 --result-in-flight-entries 768 \
  --funds-fragment-limit 24 --node-cpus 0 --client-cpus 2 --cpu-set 0-6 --records-storage bind --shm-mib 640 \
  --compact-results --result-read-entries 96 --admission-batch --batch-admission-replies

results_dir=$(mktemp -d)
java -jar "$checkout/benchmark-jmh/build/libs/benchmark-jmh-0.0.1-SNAPSHOT-jmh.jar" \
  '.*LimitOrderPlanBenchmark.*' -bm avgt -tu ns -t 1 -f 2 -wi 2 -i 3 -w 1s -r 1s \
  -jvmArgs '-Xms512m -Xmx512m' -prof gc -rf json \
  -rff "$results_dir/plan.json" -o "$results_dir/plan.log" -foe true
```

`--kind`는 `GTC`, `LIMIT_IOC_BUY`, `LIMIT_FOK_SELL`, `LIMIT_FOK_BUY_INSUFFICIENT`로 바꿀 수 있다. 저부하 회차는 `--warmup-orders 30000 --duration-seconds 12 --target-rate 100`을 사용했다. 64건 대조에서는 `--result-read-entries 64`로 맞췄다. 접수 묶음만 적용한 회차는 `--compact-results`를 빼고, 단건 기준 회차는 `--admission-batch`와 `--batch-admission-replies`도 뺐다. 모든 개선 후 회차에서 `--result-compression`과 `--dispatch-compression`은 유지했다.
