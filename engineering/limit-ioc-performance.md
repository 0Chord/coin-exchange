# 지정가 IOC 전송 성능 검증

Phase 3 통합 커밋 `78d090f` 위에 구현한 지정가 IOC와 성능 수정분을 비교했다. Mac 한 대의 Docker에서 자금·매칭 각 3노드를 실행했다. Archive·Catalog·Consensus의 동기화 수준은 모두 2, 자금 엔진 미정산 한도는 1,024건이다. 자금 리더는 1번, 매칭 리더는 2번으로 맞췄다.

Aeron에 직접 입력했고 HTTP·PostgreSQL의 성능은 측정하지 않았다. 적격한 반대 호가를 충분히 깔아 **주문마다 한 번, 같은 가격에서 전량 체결**되게 했다. 혼합은 동일 가격의 GTC와 지정가 IOC 매수를 번갈아 넣었다. 포화 회차마다 100,000건을 예열하고 20초간 측정했다. 비교 기준의 정산 확인은 1ms 간격 조회를 사용했다. 결과 직접 읽기는 껐다. TPS는 측정창 안의 처리 건수다. 아래 전량 정산 수에는 측정창 종료 후 처리된 소량도 포함한다.

## 포화 비교

| 실행 | 접수 / 정산 TPS | 접수 p95 / p99 (ms) | 정산 p95 / p99 (ms) | 전량 정산 | 32건 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 기준 GTC 매수 | 39,159.00 / 39,107.80 | 14.9 / 25.6 | 49.1 / 87.5 | 783,308 | 24,294 |
| 기준 GTC 매도 | 41,399.70 / 41,347.15 | 14.1 / 21.7 | 45.2 / 59.5 | 828,095 | 25,690 |
| 개선 전 IOC 매수 | 23,710.90 / 23,690.10 | 25.8 / 36.7 | 72.8 / 91.1 | 474,954 | 0 |
| 개선 전 IOC 매도 | 21,930.60 / 21,890.30 | 29.2 / 42.3 | 83.4 / 112.2 | 438,958 | 0 |
| 개선 전 혼합 매수 | 24,687.95 / 24,651.60 | 24.3 / 32.4 | 68.2 / 85.9 | 494,184 | 0 |
| 접수만 묶음 · IOC 매수 | 25,794.35 / 25,754.35 | 21.2 / 30.4 | 69.0 / 91.5 | 516,015 | 16,089 |
| 접수만 묶음 · IOC 매도 | 22,943.00 / 22,895.00 | 25.8 / 39.2 | 82.3 / 128.3 | 459,052 | 14,298 |
| 접수만 묶음 · 혼합 매수 | 20,597.55 / 20,546.35 | 31.7 / 43.4 | 91.3 / 121.4 | 412,079 | 0 |
| 결과 형식 변경 뒤 GTC 매수 대조 | 37,431.50 / 37,380.30 | 15.8 / 34.4 | 55.7 / 128.7 | 748,758 | 23,242 |
| 결과 형식 변경 · IOC 매수 | 43,414.15 / 43,362.95 | 13.2 / 19.5 | 42.9 / 58.1 | 868,411 | 26,917 |
| 결과 형식 변경 · IOC 매도 | 36,829.55 / 36,773.55 | 17.1 / 34.1 | 60.4 / 88.0 | 736,623 | 22,788 |
| 결과 형식 변경 · 혼합 매수 | 33,941.55 / 33,898.10 | 19.4 / 33.4 | 57.6 / 92.7 | 679,114 | 0 |
| 1차 · IOC 매수 | 36,592.70 / 36,541.50 | 16.3 / 25.6 | 52.5 / 74.0 | 731,982 | 22,682 |
| 1차 · IOC 매도 | 42,368.10 / 42,316.90 | 14.0 / 20.8 | 43.8 / 60.2 | 847,490 | 26,253 |
| 1차 · 혼합 매수 | 39,016.30 / 38,981.10 | 15.7 / 21.8 | 42.9 / 54.5 | 780,774 | 0 |

접수만 묶었을 때는 순수 IOC의 접수 묶음 수가 늘었지만 정산 증가폭은 작았다. 기존 결과 압축은 GTC와 시장가를 각각 지원했다. 지정가 IOC가 섞여 일반 결과 형식으로 돌아가는 비용을 줄이기 위해, 단일 전량 체결에는 지정가·유효 조건·체결과 자동 종료를 복원할 수 있는 결과 형식을 추가했다. 이 형식은 기존 압축 설정을 켠 경우에 사용한다. 부분·미체결·복수 체결은 일반 형식을 사용한다. 혼합 입력에는 접수 묶음이 생기지 않아 결과 전송의 차이를 별도로 관측할 수 있었다.

기존 압축을 사용한 GTC·시장가 형식의 바이트 배치를 보존했다. 새 요청 묶음은 주문 조건과 IOC 허용 표시를 모든 주문에 유지한다. 압축을 켜면 주문·정산 양쪽 구성 지문과 Aeron 주 버전으로 기존 설정의 노드와 구분한다. 새 결과 형식은 압축을 끈 노드가 직접 받거나 Archive에서 읽어도 적용하지 않는다. 압축 설정을 사용하는 기존 실행 기록의 버전 전환은 별도 범위다.

## 초당 100건

1차 빌드에서 30,000건 예열 뒤 12초 동안 최대 초당 100건을 넣었다.

| 입력 | 접수 / 정산 TPS | 접수 p95 / p99 (ms) | 정산 p95 / p99 (ms) | 전량 정산 | 32건 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: |
| GTC 매수 | 100.00 / 100.00 | 2.6 / 6.1 | 9.3 / 15.1 | 1,200 | 0 |
| IOC 매수 | 100.00 / 100.00 | 7.5 / 27.5 | 22.1 / 55.0 | 1,200 | 0 |
| 혼합 매수 | 100.00 / 100.00 | 4.8 / 21.5 | 16.8 / 48.6 | 1,200 | 0 |

첫 회차에서 IOC와 혼합의 지연 상위 구간이 길게 나왔다. IOC 매수는 1차 → 개선 전 → 1차 순으로 각각 75,000건을 예열하고 20초씩 다시 비교했다. 같은 마지막 환경에서 GTC 저부하도 기록했다. 각 회차의 정산 지연과 접수 지연을 그대로 표시한다.

| 입력 | 접수 / 정산 TPS | 접수 p95 / p99 (ms) | 정산 p95 / p99 (ms) | 전량 정산 | 32건 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1차 A · IOC 매수 | 100.00 / 100.00 | 5.0 / 13.8 | 15.2 / 33.5 | 2,000 | 0 |
| 개선 전 · IOC 매수 | 100.00 / 100.00 | 26.4 / 81.9 | 58.2 / 151.2 | 2,000 | 0 |
| 1차 B · IOC 매수 | 100.00 / 99.95 | 7.8 / 46.2 | 23.1 / 144.0 | 2,000 | 0 |
| 1차 B · GTC 매수 | 99.90 / 99.85 | 21.8 / 85.6 | 57.7 / 174.1 | 1,999 | 0 |

저부하에서는 32건 접수 묶음이 한 번도 발생하지 않았다. 개선 전에도 p99가 높은 회차가 있었고, 같은 1차 빌드의 반복 사이에도 편차가 컸다. 이 결과만으로 지연 꼬리의 원인이나 안정된 지연 상한을 정할 수 없다. 모든 저부하 회차에서 발행한 논리 주문은 최종 정산됐다.

## 혼합 접수 묶음 추가 실험

32건에 공통 가격·수량을 한 번만 적고, 주문마다 GTC와 IOC를 구분하는 형식을 시험했다. 20초씩 두 번 대조했으며, 다른 포화 시험과 같은 내구 수준·리더 배치·미정산 한도를 사용했다.

| 회차 | 접수 / 정산 TPS | 접수 p95 / p99 (ms) | 정산 p95 / p99 (ms) | 전량 정산 | 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 기준 A · 혼합 | 38,975.95 / 38,935.75 | 16.0 / 22.5 | 43.2 / 54.6 | 779,867 | 0 |
| 후보 A · 혼합 | 35,724.25 / 35,673.05 | 17.0 / 27.0 | 57.8 / 79.8 | 714,613 | 22,136 |
| 기준 B · 혼합 | 37,247.60 / 37,224.25 | 16.7 / 23.5 | 46.7 / 58.9 | 745,540 | 0 |
| 후보 B · 혼합 | 34,324.85 / 34,273.65 | 17.4 / 38.0 | 58.3 / 134.7 | 686,625 | 21,274 |
| 기준 A · GTC 매수 | 36,483.05 / 36,431.85 | 17.5 / 30.1 | 56.6 / 104.5 | 729,789 | 22,623 |
| 후보 A · GTC 매수 | 34,552.00 / 34,507.20 | 17.9 / 30.5 | 55.7 / 90.3 | 691,296 | 21,449 |
| 기준 A · IOC 매수 | 37,874.30 / 37,823.10 | 15.7 / 26.5 | 53.5 / 79.5 | 757,614 | 23,436 |
| 후보 A · IOC 매수 | 40,997.85 / 40,959.45 | 14.1 / 21.9 | 48.1 / 64.5 | 820,341 | 25,401 |

혼합 후보는 두 회차 모두 정산 TPS가 약 8% 낮았다. 용량 제한으로 재시도한 접수는 기준 11.0%·11.7%, 후보 17.1%·15.8%였다. 분모는 전량 정산 건수이며 재시도는 같은 주문의 중복 시도를 포함한다. 전송 묶음 증가만으로 전체 개선을 입증할 수 없어 이 혼합 형식은 제거했다.

같은 실험에서 기존 동종 묶음에도 영향을 주는 복구 원장 오류를 확인했다. 한 접수 프레임에서 생성된 예약은 Archive 위치가 같다. 각 예약을 연속 원장 순번으로 유지하고, 그 위치를 공유하는 예약도 스냅샷 뒤 재생과 PostgreSQL 반영에서 허용했다. 같은 원장 순번을 다시 받으면 저장된 내용과 비교하고, 금액이 다른 재전송은 반영을 차단한다.

## 저부하 측정 부하 대조

같은 시험 이미지에서 지정가 IOC 매수를 20초씩 100건/s로 입력했다. 세 회차 사이에는 정산 상태를 묻는 시점만 바꿨다. 기존 설정은 미확인 주문이 없어도 조회한다. `--progress-only-when-pending`은 접수된 주문의 정산을 기다리는 동안만 조회한다.

| 상태 조회 | 접수 / 정산 TPS | 접수 p95 / p99 (ms) | 정산 p95 / p99 (ms) | 조회 명령 | 전량 정산 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 항상 A | 100.00 / 100.00 | 2.9 / 6.2 | 9.7 / 16.7 | 14,153 | 2,000 |
| 정산 대기 중 | 100.00 / 99.95 | 3.2 / 4.5 | 9.5 / 13.0 | 6,002 | 2,000 |
| 항상 B | 100.00 / 100.00 | 8.4 / 26.0 | 24.9 / 68.0 | 12,202 | 2,000 |

이 옵션으로 관측에 필요한 명령이 51~58% 줄었다. 조회 빈도에 따라 관측 시점도 달라지므로 표의 p99로 엔진 변경의 효과를 추정할 수 없다. 별도 구간 계측 회차에서 3,500건의 정산 p99는 13.6ms였다. 그 회차의 내부 표본에서 결과 송신부터 자금 응답까지 p99는 4.2ms 이하였고, 결과 송신부터 매칭 ACK 확정까지는 8.4ms 이하였다. 이전 100ms대 지연은 재현되지 않아 원인은 확정하지 않았다.

## 최종 60초 부하

혼합 접수 형식을 걷어낸 빌드에서 지정가 전량 체결 시 다음 호가를 더 읽지 않도록 했고, 두 주문만 참여하는 정산에서 중복 검사 컬렉션과 같은 원문 검사를 줄였다. 이 두 변경의 개별 처리량 기여는 계측하지 않았다. 100,000건을 예열한 뒤 각 회차를 60초로 맞췄다.

| 회차 | 접수 / 정산 TPS | 접수 p95 / p99 (ms) | 정산 p95 / p99 (ms) | 전량 정산 | 접수 묶음 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 직전 빌드 · 혼합 매수 | 39,955.23 / 39,938.17 | 16.0 / 22.9 | 42.3 / 54.6 | 2,397,442 | 0 |
| 최종 빌드 · 혼합 매수 A | 32,676.37 / 32,665.72 | 20.8 / 35.2 | 55.8 / 95.5 | 1,961,095 | 0 |
| 최종 빌드 · 혼합 매수 B | 40,301.48 / 40,284.42 | 15.5 / 21.0 | 41.1 / 50.3 | 2,418,217 | 0 |
| 최종 빌드 · IOC 매수 · 진척 포함 | 42,714.60 / 42,698.20 | 14.0 / 24.0 | 45.0 / 76.7 | 2,563,012 | 97,071 |
| 최종 빌드 · IOC 매수 · 진척 포함 + 결과 직접 읽기 | 47,716.77 / 47,699.70 | 12.4 / 19.4 | 37.2 / 59.5 | 2,863,134 | 100,246 |

혼합은 직전 빌드 39,938 TPS, 최종 빌드 32,666·40,284 TPS를 관측했다. 이 회차들로는 혼합 처리량이 개선됐다고 판단할 수 없다. IOC 두 회차는 기존 접수 묶음 응답에 확정된 정산 순번을 포함했다. 결과 직접 읽기를 켠 회차의 정산 TPS 차이는 +11.7%다. IOC는 두 회차에서 각각 97,071개와 100,246개의 정산 진척을 응답으로 받았다. 수치는 단일 마켓·동일 가격·주문당 전량 체결 한 번인 Aeron 직접 입력에 한정된다.

## 정합성 확인

각 회차에서 여섯 사본의 적용 순번, 체결·IOC 종료 이벤트 수, 잔고·예약·수수료, 주문장 잔량을 대조했다. 측정창에 발급한 주문은 모두 접수·정산됐고 시험 전용 컨테이너와 저장소를 회수했다. 첫 성능 수정의 앱 검사 179건에는 실제 HTTP·PostgreSQL 6건, 코덱·역할 시작·스냅샷 회귀를 포함했다. 추가 수정 뒤 매칭 198건, 거래 495건, 앱 227건을 실행했다. 앱 검사에는 같은 접수 로그 위치에서 예약 32건을 기록한 뒤 스냅샷 이후 재생과 같은 토큰 재전송을 확인한 사례, PostgreSQL에 두 예약을 나눠 반영하고 중복·변조를 검증한 사례가 포함됐다. 실패·오류·건너뜀은 0건이며 Kotlin 스타일 검사도 통과했다.

각 수치는 짧은 로컬 회차 실측이다. 여러 마켓 지속 부하, 부분 체결 비중이 높은 부하, 운영 HTTP·PostgreSQL 지연과 혼합 버전 전환은 이번 측정 범위 밖이다.

## 재현

저장소 루트에서 다음을 실행한다. `--kind`에 `GTC`, `GTC_SELL`, `LIMIT_IOC_SELL`, `MIXED_LIMIT_BUY`를 선택할 수 있다. 최종 60초 비교에는 `--duration-seconds 60`을 사용하고, IOC 진척 포함 회차에는 `--admission-settlement-progress`를 추가한다. 결과 직접 읽기 회차에서는 `--direct-result-reads`를 추가한다. 저부하 대조에는 `--warmup-orders 75000 --duration-seconds 20 --target-rate 100`과 선택적으로 `--progress-only-when-pending`을 사용한다.

```sh
root="$(git rev-parse --show-toplevel)"
./gradlew -p "$root" --no-daemon --max-workers=3 :app-api:stageFundingVerificationRuntime
docker build -f "$root/app-api/src/test/docker/aeron-order-delivery/Dockerfile" \
  -t exchange-settlement:limit-ioc-max-retained "$root/app-api/build/aeron-verification"
python3 "$root/app-api/src/test/scripts/market-order-comparison.py" \
  --root "$root" --image exchange-settlement:limit-ioc-max-retained \
  --label limit-ioc-reproduce --kind LIMIT_IOC_BUY --warmup-orders 100000 --duration-seconds 20 \
  --admission-batch --batch-admission-replies --producer-idle-backoff --pending-response-headroom 128 \
  --historical-jvm-gc --funds-heap-mib 384 --result-compression --compact-results --dispatch-compression \
  --order-read-entries 256 --result-read-entries 96 --order-in-flight-entries 768 --result-in-flight-entries 768 \
  --funds-fragment-limit 24 --node-cpus 0 --client-cpus 2 --cpu-set 0-6 --records-storage bind --shm-mib 640
```

원본은 `app-api/build/reports/market-order-comparison`의 다음 회차에 보관했다. 해시는 각 회차 `evidence.json`의 SHA-256이다.

| 회차 | 이미지 ID | SHA-256 |
| --- | --- | --- |
| `limit-ioc-pr-baseline-high/gtc-market226d3c50eed5b` | `8184cc4809f6` | `e38e0e849a2c20c354b6809547285676cd32e3ae1403e96836b0579d52da3cee` |
| `limit-ioc-pr-baseline-high/gtc_sell-market2261543f4b26f` | `8184cc4809f6` | `760288c2e8eb53b35b49cf9be6d679be58275cbf5d91739ae979fe60cab17193` |
| `limit-ioc-pr-baseline-high/limit_ioc_buy-market22694fc0be7c9` | `8184cc4809f6` | `9c1416cb1e50e7411e1b9ad77ab7ccda1f1a181ffa30f8cecfd3572ec528021f` |
| `limit-ioc-pr-baseline-high/limit_ioc_sell-market22646b0a2617b` | `8184cc4809f6` | `41830e2a81b65b8b761b0888f3a521edbe2aa0bdec25f98734d8cf835eb25411` |
| `limit-ioc-pr-baseline-high/mixed_limit_buy-market226e3f15a34e5` | `8184cc4809f6` | `bb8d980b50c796166332a74b3ed4400de397910332d17a4206a60541dfa717de` |
| `limit-ioc-pr-admission-high/limit_ioc_buy-market22614e0b8f6cf` | `f7d0c7de301a` | `6a28fcbb90bc6f8fac853bf62fbb8793de68b75dd8f9af80057f2da0ecf2a6fe` |
| `limit-ioc-pr-admission-high/limit_ioc_sell-market226ab08a7d15f` | `f7d0c7de301a` | `153bc604c7a4696d2b5b319e784ef0c48649789ed19bbdbd0ec08131a6980745` |
| `limit-ioc-pr-admission-high/mixed_limit_buy-market2265292a2db82` | `f7d0c7de301a` | `4c52c0cd037319150b6b682df2080f4450afea8f6bda0f604a31b0783f13ceb5` |
| `limit-ioc-pr-compact-high/gtc-market226ca9d1290d4` | `dd79a77f7661` | `fd2bed72f91e63b005d5f06715b494eac56729abcb0ab2fabad27c25863e115f` |
| `limit-ioc-pr-compact-high/limit_ioc_buy-market226cdd8a595bd` | `dd79a77f7661` | `ae55e75fd7c94b857bb7e7a229244b99c13cc6b229209aee7085f9f4e4dc3afa` |
| `limit-ioc-pr-compact-high/limit_ioc_sell-market226bfdd29e555` | `dd79a77f7661` | `76da09b6d3286d3420e91ea7d63f23deee74591a63305184db331cfa6bc4f2eb` |
| `limit-ioc-pr-compact-high/mixed_limit_buy-market226b5c8acd445` | `dd79a77f7661` | `17ae062d989976636e53ce18313cb8dd80410a2c989c3ead11a8a25872fd6730` |
| `limit-ioc-pr-final-high/limit_ioc_buy-market226a58e377006` | `097928df6eaa` | `a94b1acc050aba253e609a83fc79e74295ff28749f05b72f0f4e55db843ba97e` |
| `limit-ioc-pr-final-high/limit_ioc_sell-market2261ccd2ea8c1` | `097928df6eaa` | `5f2eecec70c80055de6994c9bd620e3e4043d80c63de339690dae494ec54243b` |
| `limit-ioc-pr-final-high/mixed_limit_buy-market22652ba56cf67` | `097928df6eaa` | `39955ac0095ecaed3656d5cfeeae501b4c421e24b95d9d51ed24408616581296` |
| `limit-ioc-pr-final-low-100/gtc-market226bcee7bcae4` | `097928df6eaa` | `5bb527b23d31e671a84d070eb368716dcdf54d835451129f5aa27d930e742ec5` |
| `limit-ioc-pr-final-low-100/limit_ioc_buy-market226bfbff29454` | `097928df6eaa` | `3913c64517ba1ca9b68ce71ad670ced7b067049699699a16f8514edcc8d99788` |
| `limit-ioc-pr-final-low-100/mixed_limit_buy-market226ac2175e549` | `097928df6eaa` | `1bdcc251bab33e21b21f11ff1eeb0b1dc8be2b36baa8f82bd53fe5d463593b60` |
| `limit-ioc-pr-low-repeat-final-a/limit_ioc_buy-market226b847f46e21` | `097928df6eaa` | `c9e7efbe1a8df543d249729cc51831fd73baba2b6f612c99d9ce8cf039fd567b` |
| `limit-ioc-pr-low-repeat-before/limit_ioc_buy-market226b478735676` | `8184cc4809f6` | `be4fda4c52bd4ad949e98a2f85e20068f5f594070a032418a471521e345d17a3` |
| `limit-ioc-pr-low-repeat-final-b/gtc-market22647bc009eb2` | `097928df6eaa` | `8640a2ecba3cc4752438f90dae7d0ad21c1035315d9eb4629a5b79e41f23ced7` |
| `limit-ioc-pr-low-repeat-final-b/limit_ioc_buy-market226e16bfae6a4` | `097928df6eaa` | `dbc1c54f82294d5d0238640770f456fc4c1b61e375961fe9b7c8da5642e7d126` |

추가 대조의 회차와 근거다.

| 회차 | 이미지 ID | SHA-256 |
| --- | --- | --- |
| `limit-ioc-pr-max-baseline-high/gtc-market22646f6215096` | `097928df6eaa` | `e10e25b5615da25b01c89252970a0eceb8c6007d96b491591bf812d7395a624a` |
| `limit-ioc-pr-max-baseline-high/limit_ioc_buy-market226a0fbe420aa` | `097928df6eaa` | `227e378ca85c0bb8bde6d00b547a0e8019f5d46148901079bc8e09dd6c558dff` |
| `limit-ioc-pr-max-baseline-high/mixed_limit_buy-market2263aa6fdcb64` | `097928df6eaa` | `c98c779a2d9d312da6cece97a3289fe3bb5bb50af67d34de28cddaddc749a928` |
| `limit-ioc-pr-max-baseline-repeat/mixed_limit_buy-market22622d8a41af5` | `097928df6eaa` | `6a13037dbca7245350b09353278d4621ee32ee05cdd9fbcfa40f5a3541d292a2` |
| `limit-ioc-pr-max-baseline-sustained-mixed/mixed_limit_buy-market22653fd2b7412` | `097928df6eaa` | `498bab8c13275ba0002f39bc94f03aeb9c63d1fe3bd20461e371cea5b978c122` |
| `limit-ioc-pr-max-candidate-high/gtc-market226a7af0a5cae` | `5c00f12b74d3` | `0b726892490c122236f8f94d4bd165614f607f9372e04026ee47a30cc5e4844b` |
| `limit-ioc-pr-max-candidate-high/limit_ioc_buy-market2265739d31ea7` | `5c00f12b74d3` | `f5bd6894f3621fb84ddef75ed44c8126058ba67ef6275c780c30c372ab84f69f` |
| `limit-ioc-pr-max-candidate-high/mixed_limit_buy-market2266996637d9f` | `5c00f12b74d3` | `b2590828831e02e63fa6a541306c4cf083121b372099a268dce0e0fceeb1214a` |
| `limit-ioc-pr-max-candidate-repeat/mixed_limit_buy-market2263e5df8bd00` | `5c00f12b74d3` | `ca6c6e7e68c71d7346eb714c1777e637c98216042221ba480ff279ba27a23a23` |
| `limit-ioc-pr-max-low-observer-off-a/limit_ioc_buy-market226713ced31be` | `5c00f12b74d3` | `57a60e41550dc9c4d4dace5d8ac45fbddb8ae0fe6df19eecd99cdab32bcbb665` |
| `limit-ioc-pr-max-low-observer-off-b/limit_ioc_buy-market22653771f555b` | `5c00f12b74d3` | `a0e2482f0ac5ec9e5b2126be646d3438fe8dc3519d4a52084f3ab4ca115c95c7` |
| `limit-ioc-pr-max-low-observer-on/limit_ioc_buy-market226f4b34fff06` | `5c00f12b74d3` | `822a1928a7a4b570adf141bc22a7283d371d34698c604acee385253bfc24fd26` |
| `limit-ioc-pr-max-retained-ioc-push/limit_ioc_buy-market226e39b5a8160` | `76e74adf0720` | `4d316d90cbfae76e16b0b1a439ca46e00d6253772de640699271552d97ac05f8` |
| `limit-ioc-pr-max-retained-ioc-push-direct/limit_ioc_buy-market22683ce5cfdae` | `76e74adf0720` | `356e7efecac0c0ba9fa5566e56d02cf920d22b8b5649e3a88f17815f82a58cbb` |
| `limit-ioc-pr-max-retained-mixed/mixed_limit_buy-market226f4b9ea99d0` | `76e74adf0720` | `f941fc1c9e029a5419876743ac999a33fb63e0c013d1f24abe010bdf11b6042b` |
| `limit-ioc-pr-max-retained-mixed-repeat/mixed_limit_buy-market2261a8bfc4cea` | `76e74adf0720` | `f4b3e906282d8d5297a76fed6c947ec053fad1def2f2635166419061132dfdba` |
