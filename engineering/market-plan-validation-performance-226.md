# 시장가 재계산 제거·예산 탐색 축소 #226

기준 코드는 #227이 반영된 Phase 3 통합 `ec235cc800f15f0267160801892848ef8f3a6485`다. 처음에는 `MatchingEngine.kt`의 후보 재계산을 제거했고, 후속으로 `MarketOrderMatching.kt`의 예산 탐색을 좁혔다. 제품 변경은 이 두 파일이며 입력·전송·로그·스냅샷 형식은 바꾸지 않았다.

**아래 3+3노드 성능표는 후보 재계산 제거 단계만 측정했다. HTTP·PostgreSQL은 제외했다. 예산 탐색 축소까지 반영한 최신 코드의 TPS나 PostgreSQL 저장 완료까지의 성능으로 인용하지 않는다.** PostgreSQL을 사용한 세 HTTP 검사는 기능·정합성 확인이다.

## 바꾼 판단

기존 시장가 후보 검증은 `prepareMarket()`을 다시 실행해 새 체결 목록과 종료 이벤트를 만들었다. 매수에서는 수수료 포함 예산의 최대 수량 이진 탐색도 반복했다.

이제 발급한 후보의 이벤트·금액·수량 보존은 기존 `MatchingResultState.validateCompleteEvents()`로 검사하고, 후보의 maker 목록을 현재 가격·FIFO 순서와 직접 대조한다. maker 값과 주문 ID 인덱스가 모두 일치해야 한다. 아직 쓸 수 있는 상대를 남겼는지는 마지막 경계에서만 판단한다.

- 매도 수량 완료 또는 매수 예산 완전 소진이면 다음 주문을 읽지 않는다.
- 유동성 없음이면 실제 다음 상대가 없어야 한다.
- 가격 보호 종료이면 다음 상대가 고정된 시작 호가의 보호 범위 밖이어야 한다.
- 예산 부족이면 최소 수량 한 step의 추가 대금·누적 수수료도 예산에 들어가지 않아야 한다. 부분 체결 maker가 있으면 같은 maker의 잔량을 확인한다.

최대 수량 이진 탐색은 후보 생성에만 남는다. 검증에서 결과를 새로 생성하지 않지만 체결 목록 순회와 금융 합계 검사는 계속 수행한다. LIMIT/GTC 분기는 유지했다. 원격에서 받은 결과·복구 입력의 검증도 줄이지 않았다.

## 회귀와 반례

`MatchingPlanContractTest`에 시장가 사례 7개를 추가했다. 양 방향의 maker 잔량·FIFO·우선 호가 변경, 유동성 추가, 보호 경계 변경, 다음 호가의 구매 가능 여부, 정상 부분 maker·예산 소진 경계를 확인한다. 미체결 보호 경계의 신원만 바뀌고 결과는 같으면 기존과 같이 허용한다.

새 인덱스 손상 테스트는 기존 코드에서 실패했다. 뒤쪽 maker의 인덱스가 없으면 앞쪽 maker를 변경한 뒤 실패할 수 있었다. 수정 후에는 전체 인덱스를 첫 쓰기 전에 대조해 원래 상태를 보존한다. 부정 사례는 `apply()`와 `validate()` 모두의 거절 및 주문장·인덱스·중복 ID·순번 무변경을 검사한다.

| 실행 | 결과 |
| --- | --- |
| 변경 전 계약 테스트 | 29건 중 새 인덱스 손상 1건 실패; 기존 문제 재현 |
| 후보 재계산 제거 후 domain-matching | 186건, 실패·오류·skip 0 |
| 예산 탐색 축소까지 반영한 domain-matching | 189건, 실패·오류·skip 0 |
| 변경 후 domain-trading | 481건, 실패·오류·skip 0 |
| 실제 HTTP·PostgreSQL | 시장가 BUY·SELL 및 GTC 후속 체결 3건, 실패·오류·skip 0 |
| 관련 Kotlin 스타일 검사 | 통과 |

별도 작성 대화 없이 고정 snapshot을 검토한 리뷰어는 기존 41건과 독립 검사 4건을 실행했다. 독립 검사에는 정상 후보 3,000건과 같은 순번의 주문장 변경 3,000건을 전체 재계산 결과에 대조하는 검사가 포함된다. 45건 모두 통과했고 범위 안의 미해결 결함은 발견하지 못했다. 저장소 검사와 중복되므로 수를 합산하지 않는다. 제품·계약 테스트 snapshot 패치 SHA-256은 `6a2ff2a6a498d296f09f12b3a3070adce5504b6a72acce92677e4e944849766d`다.

## 비교 조건

같은 Mac의 Docker에서 자금 3개 JVM·매칭 3개 JVM을 사용한다. 각 노드의 Archive·카탈로그·Consensus 저장 동기화 수준은 실제 컨텍스트에서 `2/2/2`인지 확인한다. 노드별 1 CPU·768MiB, JVM 최대 힙 256MiB, 미정산 한도 1,024건이다. Docker는 8 vCPU·약 10GiB이며 컨테이너 JDK는 Corretto 25.0.4.1이다. 자금 리더는 member 1, 매칭 리더는 member 2로 고정했다. 시험용 전송·활성 원문 보관 예산은 각각 1MiB로 맞췄으며 모든 회차에서 용량 거절이 없었다. PostgreSQL 반영·HTTP·외부 복구본은 이번 직접 Aeron 비교 경로에서 제외한다.

세 종류 모두 같은 가격 100의 maker 한 건을 먼저 대기시키고, 주문당 수량 1·체결 1건으로 맞춘다. maker·taker 수수료는 각각 1%다. GTC BUY는 즉시 체결할 가격과 수량을 주고, MARKET BUY는 총예산 101, MARKET SELL은 수량 1을 보낸다. 시장가 보호 비율은 10%다. 예열 2,000건이 모두 정산된 뒤 새 표본으로 10,000건을 측정한다.

접수 TPS는 측정 시작부터 마지막 접수 응답, 정산 TPS는 마지막 자금 정산 순번 관측까지의 전체 경과로 나눈다. p95·p99도 측정 주문 전체와 drain을 포함하며 0.1ms 상한으로 집계한다. 정산 지연에는 약 1ms 간격의 순번 조회와 응답 대기가 포함된다. 매칭 계산 한 번의 지연이 아니다.

측정 뒤 세 자금 사본의 사용자 잔고·예약·수수료·자산 총량, 세 매칭 사본의 maker 잔량과 적용·정산 ACK 순번, 전송 대기 0을 확인한다. 이 단일 호가·전량 체결 비교를 여러 호가 체결·잔량 반환·장기 지속 처리량으로 확대하지 않는다. 과거 약 5.1만 TPS 고정 빌드와도 입력 형식·실행 경로가 같다는 근거 없이 비교하지 않는다.

## 후속: 예산 안으로 탐색 범위 축소

기존 매수 탐색은 maker 전체 수량을 상한으로 삼았다. 가격 100·예산 101·수량 step 1에서 maker가 1조 개를 보유해도 1조 step에서 탐색을 시작했다. 이제 최소 step 대금을 한 번 계산하고 `min(maker step 수, 남은 대금 예산 / step 대금)`으로 상한을 좁힌다. 이 예시의 상한은 1이다.

마켓의 tick·step은 대금을 정수 단위로 정확하게 표현하도록 이미 검증됐다. 따라서 후보 step 수에 step 대금을 곱해 정확한 대금을 얻고, 매 후보에서 가격·수량의 대금을 다시 나누지 않는다. 상한 때문에 대금 곱셈과 수량 곱셈은 각각 남은 예산과 maker 수량을 넘지 않는다. 누적 대금의 실제 수수료를 확인하는 기존 판정은 유지한다. 최소 step 자체의 대금이 Long을 넘으면 어떤 양수 수량도 Long 예산에 들어갈 수 없으므로 0을 선택한다.

새 검사 3개는 scale 0/2/8/18, 비기본 tick·step, 0~100% 수수료, 이전 체결 대금·수수료 나머지를 포함한 3,168개 조합을 작은 수량의 완전 탐색과 대조한다. 별도로 최소 step overflow와 Long 최대 예산·누적 대금·최대 scale을 확인한다. 최종 매칭 189건·자금 481건 및 실제 HTTP/PostgreSQL 3건이 통과했다. 이 변경의 3+3노드 TPS는 아직 재측정하지 않았다.

후속 변경도 별도 고정 snapshot에서 독립 검토했다. 제공된 계약·시장가 검사 44개와 독립 검사 2개, 총 46개가 통과했다. 독립 검사는 모든 scale 0~18과 Long 경계의 57,456개 조합을 구현과 다른 BigInteger 대수식에 대조하고, 55개 다중 maker 실행의 FIFO·누적 수수료·예산 보존을 확인했다. 범위 안의 미해결 결함은 발견하지 못했다. 이 46개에는 기존 검사가 중복된다. 최종 제품·계약 테스트 패치 지문은 `a7d1922bf9538ac7b3dd0ea1afe5f006578e6387f9bb2d82307e74cbf422f91e`다.

## 2026-12-01 실측: 후보 재계산 제거 단계

주문 종류마다 변경 전 → 변경 후를 번갈아 한 번씩 실행했다. 표의 지연은 ms이며 각 주문 10,000건 전체 표본의 상한이다.

| 주문 | 빌드 | 접수 TPS | 정산 TPS | 접수 p95 / p99 | 정산 p95 / p99 |
| --- | --- | ---: | ---: | ---: | ---: |
| GTC BUY | 변경 전 | 1,056.36 | 992.47 | 80.6 / 144.9 | 1,396.1 / 1,644.6 |
| GTC BUY | 변경 후 | 951.61 | 894.27 | 115.2 / 217.7 | 1,500.0 / 1,565.1 |
| MARKET BUY IOC | 변경 전 | 912.30 | 854.80 | 110.2 / 182.2 | 1,554.6 / 1,700.8 |
| MARKET BUY IOC | 변경 후 | 1,077.14 | 1,010.30 | 30.1 / 67.3 | 1,388.5 / 1,508.6 |
| MARKET SELL IOC | 변경 전 | 1,067.13 | 1,000.42 | 58.2 / 70.3 | 1,392.0 / 1,544.4 |
| MARKET SELL IOC | 변경 후 | 1,002.12 | 943.89 | 35.6 / 46.2 | 1,456.5 / 1,590.6 |

MARKET BUY의 정산 TPS는 이번 관측에서 18.2% 높았고 p99는 1,700.8 → 1,508.6ms였다. GTC는 정산 TPS가 9.9% 낮았고 MARKET SELL은 5.7% 낮았다. GTC 분기 소스는 바뀌지 않았지만, 한 쌍의 짧은 결과만으로 차이의 원인이나 재현 가능한 개선·회귀율을 확정할 수 없다. 매수의 이진 탐색·결과 객체 재생성을 검증에서 제거했다는 코드 변경과 전체 클러스터 처리량의 변화는 구분한다.

측정 주문 총 60,000건과 예열 12,000건은 모두 정산됐다. 접수 거절·용량 거절·음수 offer는 0이다. 36개 노드 체크포인트의 잔고·예약·수수료·총량·maker 잔량·연속 적용/정산 순번을 수식으로 대조했고, 전송 대기는 모두 0이었다. 메이커 대기 주문 한 건의 예약은 의도적으로 유지된다. 독립 Archive 재생으로 다시 감사한 결과는 아니다.

모든 실행에서 생성한 컨테이너와 볼륨을 정리했다. 독립 검토자가 시험 도구의 시간 경계와 재시도·ACK, 원본 금융 수식, 여섯 실행의 36개 체크포인트를 확인했다. 처음 발견한 정리 실패의 성공 오표기와 실행 도구 지문 연결 누락은 수정했고 최종 검토에서 해소됐다. 실제 실행한 시험 도구 5개 클래스의 바이트는 두 이미지에서 같으며, 제품 실행물 차이는 `domain-matching.jar` 하나다.

이번 약 1천 TPS의 단건 입력·노드별 1 CPU 비교를, 과거 접수 32건 배치·별도 고정 실행물의 약 5.1만 TPS와 직접 대조하지 않는다. 이번 실행은 동일한 기본 진입점에서 검증 변경을 비교한 결과이며, 현재 서비스의 최대 처리량을 측정한 결과도 아니다. 성능 차이의 구간별 원인은 이번에 계측하지 않았다.

## 결과와 재현

- [비교 집계](results/market-plan-validation-226/published/comparison.json)
- [변경 전 측정·여섯 사본 상태](results/market-plan-validation-226/published/baseline.json.gz) · [변경 후 측정·여섯 사본 상태](results/market-plan-validation-226/published/optimized.json.gz)
- [실행물·시험 도구 지문](results/market-plan-validation-226/published/artifact-manifest.json) · [두 이미지의 제품 실행물 차이](results/market-plan-validation-226/published/production-artifact-differences.json)
- [이 표를 측정한 Kotlin 소스](results/market-plan-validation-226/published/MarketOrderComparisonTool.kt.gz) · [당시 Python 실행기](results/market-plan-validation-226/published/market-order-comparison.py.gz)
- [회귀·독립 검증 집계](results/market-plan-validation-226/published/correctness.json) · [공개 파일과 로컬 원본의 SHA-256](results/market-plan-validation-226/published/checksums.json)
- [시험용 실행기](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/MarketOrderComparisonTool.kt) · [컨테이너 실행·검증](../app-api/src/test/scripts/market-order-comparison.py)

공개 측정 파일에는 접수·정산·사본 상태와 자원 한도를 담았다. 파일 지문은 공개본과 로컬 원본을 각각 식별한다. 현재 실행기에는 후속 [WAS 비교](was-scaleout-comparison-226.md) 기능이 추가됐다.

저장소 루트에서 회귀 검사를 실행한다.

```sh
./gradlew -p . --no-daemon --max-workers=2 :domain-matching:test :domain-trading:test
./gradlew -p . --no-daemon --max-workers=2 :app-api:test \
  --tests '*SplitFundsTradingHttpTest.시장가*' \
  --tests '*SplitFundsTradingHttpTest.같은 지정가 매수 주문*'
```

보존한 이미지가 로컬에 있는 경우 당시 방식으로 한 회차를 실행한다. `--kind`는 `GTC`, `MARKET_BUY`, `MARKET_SELL`을 지원한다.

```sh
python3 app-api/src/test/scripts/market-order-comparison.py \
  --root "$PWD" \
  --image exchange-market-comparison:optimized-226 --label repeat --kind MARKET_BUY \
  --warmup-orders 2000 --measure-orders 10000
```

당시 두 이미지의 기준 소스는 `ec235cc8`이다. 저장소 루트에서 현재 빌드를 별도 회차로 측정하려면 아래 명령의 이미지 태그를 위 실행 명령에 넣는다. 실행 결과는 `app-api/build/reports/market-order-comparison/`에 저장된다.

```sh
./gradlew -p . :app-api:stageFundingVerificationRuntime
docker build -f app-api/src/test/docker/aeron-order-delivery/Dockerfile \
  -t exchange-market-comparison:local app-api/build/aeron-verification
```
