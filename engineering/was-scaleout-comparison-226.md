# WAS 수와 거래 처리량 비교 #226

## 확인할 질문과 범위

앞선 시장가 비교의 약 1천 TPS에는 WAS가 없었다. 그 수치로 WAS 병목을 판단할 수 없다. 이번에는 같은 거래 엔진 실행물에 직접 Aeron 입력, LB→WAS 1대, LB→WAS 2대를 연결해 HTTP 접수와 자금 정산을 구분한다.

WAS는 실제 `ExchangeCoreApplicationKt`와 제품 Controller·UseCase·Gateway를 사용한다. WAS의 classpath에서 시험 클래스를 제외하고, 엔진과 부하 발생기에만 시험 도구를 사용한다. 새 WAS 제품 기능·자동 증설 정책·운영 배포 구성은 추가하지 않았다.

PostgreSQL은 WAS 시작의 스키마·초기화 용도다. 조회 반영 consumer를 설정하지 않으므로 거래 기록의 PostgreSQL 저장 완료 성능은 이번 측정에 포함하지 않는다. 보호 설정은 기존 `local`이며 외부 복구본·원장 대사 게이트 성능도 제외한다.

## 같은 조건으로 맞춘 부분

- 한 Mac의 Docker VM 8 CPU·약 10GiB에서 자금 3개·매칭 3개 JVM을 실행한다. 노드별 1 CPU·768MiB, 최대 힙 256MiB다.
- 실제 Archive·카탈로그·Consensus 동기화 수준 `2/2/2`, 자금 member 1·매칭 member 2 리더를 확인한다.
- WAS는 각각 1 CPU·768MiB·최대 힙 384MiB다. LB는 HAProxy 3.2의 round-robin이며 1대와 2대 비교에 같은 설정을 쓴다.
- 부하 발생기는 모든 경우에 2 CPU를 할당한다. 전체 미완료 요청 상한은 **합계 128건**이다. WAS 두 대라고 부하 상한도 두 배로 늘리지 않는다.
- 고정 가격 100의 큰 maker 한 건과 사용자 16명을 준비하고, GTC 매수 수량 1·체결 1건·maker/taker 수수료 각각 1%를 사용한다.
- 예열 2,000건이 끝난 뒤 10,000건을 별도로 측정한다. 사용자별 요청 순번은 한 발생기에서 발급하며 ACK하지 않는다. 750건/사용자는 요청 창 4,096 안에 들어간다.
- 세 경우 모두 현재의 같은 이미지 ID를 사용한다. 과거 5.1만 TPS 고정 실행물이나 이전 후보 검증 제거 단계의 이미지와 혼용하지 않는다.

## 완료와 지연의 의미

HTTP 202는 접수 확인이다. 접수 TPS·p95·p99는 HTTP 제출부터 202 응답 callback까지다. 자금 정산은 별도의 Aeron 순번 조회로 관측하며, 해당 주문의 정산을 처음 확인한 시각을 보존한다. 정산이 HTTP 응답보다 먼저 관측되면 그 실제 관측 시각을 사용한다.

각 단계는 정해진 전체 주문과 drain을 포함한다. 지연은 0.1ms 상한 histogram이며, 정산 관측에는 최소 1ms 간격의 조회·RPC·스케줄링 대기가 들어간다. 요청 생성 전의 발생기 대기는 지연 표본에 포함하지 않는다. 직접 Aeron 경로와 HTTP 경로의 응답·관측 경계는 같지 않으므로, WAS 수에 따른 효과는 특히 LB→1대와 LB→2대를 대조한다.

CPU는 cgroup의 `usage_usec`, `nr_throttled`, `throttled_usec`와 실제 quota를 기록한다. 집계 구간은 seed·준비 확인·예열·측정·재전송·최종 검사 전체다. 이 평균만으로 측정 구간의 순간 CPU 포화를 배제하지 않는다. Docker VM은 8 CPU를 공유하므로 서로 다른 실제 호스트의 수평 확장과도 구분한다.

## 정합성과 실행 증거

LB 응답에는 선택한 backend 이름을 붙여 실제 분산 여부를 확인한다. 라우팅 집계는 수신한 전체 HTTP 응답 기준이다. 응답이 모두 202인 경우에는 접수 분산 근거로도 사용할 수 있고, 오류·재시도가 섞이면 접수된 주문만의 분산과 구별한다.

마지막 원문·요청 토큰을 각 활성 WAS에 직접 다시 보내 동일 주문 ID와 최초 접수 정보를 받는지 확인한다. 그 뒤 여섯 엔진 사본의 잔고·예약·수수료·자산 총량·maker 잔량·적용/정산 순번·전송 대기 0을 수식으로 대조한다. 같은 사용자·채널의 epoch는 공통으로 한 번 준비하며 WAS별로 올리지 않는다.

시험별 이미지 ID·실행 도구 지문·자원 제한·응답과 금융 원본·정리 결과를 보존한다. 실패한 시작 시험은 성공 수치에 포함하지 않는다. 끝나면 해당 시험의 컨테이너·볼륨·네트워크를 정리하고 잔존 여부도 검사한다.

## 실행 경로

- [부하·계수 도구](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/MarketOrderComparisonTool.kt)
- [WAS·LB 실행 및 금융·자원 검증](../app-api/src/test/scripts/was-scaleout-comparison.py)
- [고정 실행물 지문](results/was-scaleout-226/published/artifact-manifest.json)

보존한 이미지가 로컬에 있으면 저장소 루트에서 아래 명령으로 비교한다.

```sh
python3 app-api/src/test/scripts/was-scaleout-comparison.py \
  --root "$PWD" \
  --image exchange-was-comparison:current-226 --label repeat --case lb2 \
  --warmup-orders 2000 --measure-orders 10000
```

`--case`는 `direct`, `lb1`, `lb2`다. 새 체크아웃에서 아래 명령으로 현재 제품과 시험 도구를 이미지로 만들어 별도 회차를 측정할 수 있다. 실행 결과는 `app-api/build/reports/was-scaleout-comparison/`에 저장된다.

```sh
./gradlew -p . :app-api:stageFundingVerificationRuntime
docker build -f app-api/src/test/docker/aeron-order-delivery/Dockerfile \
  -t exchange-was-comparison:local app-api/build/aeron-verification
```

## 2026-12-01 결과

각 구성은 한 회차다. 아래 지연 단위는 ms다. 직접 입력의 접수 응답과 HTTP 202는 프로토콜 경계가 다르다.

| 구성 | 접수 TPS | 정산 TPS | 접수 p95 / p99 | 정산 p95 / p99 |
| --- | ---: | ---: | ---: | ---: |
| Aeron 직접 입력 | 902.47 | 895.87 | 15.3 / 26.0 | 232.1 / 351.6 |
| LB → WAS 1대 | 884.17 | 880.32 | 214.8 / 300.5 | 216.0 / 272.3 |
| LB → WAS 2대 | 705.29 | 702.11 | 52.9 / 82.0 | 265.3 / 299.0 |

두 HTTP 구성의 측정 응답은 각각 10,000건 모두 202였고 거절·재시도·전송 오류는 없었다. 한 대 구성은 was1에 10,000건, 두 대 구성은 was1/was2에 각각 5,000건이 전달됐다. 모든 구성의 측정 30,000건과 예열 6,000건이 정산됐고, 18개 복제본 체크포인트의 금융 수식과 전송 대기 0 검사가 통과했다. 두 WAS 각각에 같은 토큰을 다시 보냈을 때 최초 주문 ID와 접수 정보가 같았고 금융 효과도 늘지 않았다.

CPU는 전체 부하 실행 구간의 평균 코어 사용량이다. quota가 1인 WAS의 0.82는 평균 약 0.82코어 사용을 뜻하며, 순간 사용량이나 측정 구간만의 평균은 아니다.

| 구성 | 자금 리더 | 매칭 리더 | WAS 1 | WAS 2 | LB | 발생기(2 CPU quota) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Aeron 직접 입력 | 0.78 | 0.69 | — | — | — | 1.03 |
| LB → WAS 1대 | 0.73 | 0.64 | 0.82 | — | 0.05 | 0.66 |
| LB → WAS 2대 | 0.74 | 0.63 | 0.69 | 0.70 | 0.06 | 0.62 |

한 대 WAS의 cgroup은 235개 CPU 제한 기간 중 182개에서 throttling을 기록했고, 두 대는 각각 267개 중 66개·268개 중 71개였다. 제한이 걸린 횟수의 원문이며 wall time 비율이나 HTTP 요청 지연의 기여율은 아니다. `throttled_usec`는 병렬 실행 때문에 경과 시간보다 커질 수 있어 단순 백분율로 환산하지 않았다.

## 이 결과로 말할 수 있는 것

- 이 부하에서는 두 번째 WAS가 HTTP 202의 p99를 300.5 → 82.0ms로 줄였다. 실제로 요청이 반씩 분산되는 것도 확인했다.
- 정산 TPS는 880.32 → 702.11로 낮게 관측됐다. 따라서 WAS 증설이 현재 전체 거래 처리량을 높였다는 근거는 없다.
- 앞서 WAS 없이도 약 1천 TPS였던 현상을 WAS만의 문제로 설명할 수는 없다. 현재 결과 전송 창 8건과 자금 적용 확인 왕복 등 공통 경로를 분리해 계측해야 한다.
- 발생기는 정산 미완료를 포함한 합계 128건을 유지한다. 따라서 접수 TPS도 후단 정산에 의해 조절된다. 이 표를 WAS 단독 접수 한계로 해석하거나 WAS가 병목이 될 수 없다고 단정하지 않는다.
- 단회·한 Mac·공유 8 CPU 환경이다. 두 WAS에서 처리량이 낮아진 원인의 기여율이나 반복 재현성은 이번 결과만으로 확정하지 않았다.

## 실행 및 검토 근거

첫 작은 시작 시험은 WAS의 `SplitFundsGatewayTransport` 접속 시간 초과로 부하 전에 실패했다. WAS가 delivery/http 두 네트워크에 연결된 상태에서, 응답용 endpoint를 delivery 전용 `was1-aeron`/`was2-aeron` 별칭으로 고정했다. 다른 HTTP·자원·이미지 설정은 유지했고 다음 작은 시험 100+200건이 통과했다. 실패 시험은 성능 집계에 넣지 않았고 모든 자원을 정리했다. 이 수정은 시험용 네트워크 설정이며 제품 코드는 바꾸지 않았다.

작성 대화를 받지 않은 검토자가 고정 Kotlin 실행기와 Python 실행기를 검토했다. Kotlin의 스케줄러·재시도/선행 정산 관측은 별도 300개 무작위 12,000건 추적으로 확인했다. 실제 세 실행은 원본에서 18개 금융 상태, 응답·표본 수, backend 분산, 같은 토큰 재전송, 이미지/소스/클래스 지문, 자원 한도와 CPU delta, 정리 결과를 독립적으로 다시 확인했다. 범위 안의 수정이 필요한 결함은 남지 않았다. 앞에서 명시한 해석 한계는 유지한다.

- [비교 집계와 자원 사용량](results/was-scaleout-226/published/comparison.json)
- [직접 입력 측정](results/was-scaleout-226/published/direct.json.gz) · [LB+WAS 1대 측정](results/was-scaleout-226/published/lb1.json.gz) · [LB+WAS 2대 측정](results/was-scaleout-226/published/lb2.json.gz)
- [기동 실패 시험](results/was-scaleout-226/published/failed-start.json.gz) · [별칭 수정 후 작은 시험](results/was-scaleout-226/published/verified-smoke.json.gz)
- [공개 파일과 로컬 원본의 SHA-256](results/was-scaleout-226/published/checksums.json)
- [당시 Kotlin 실행기 소스](results/was-scaleout-226/published/MarketOrderComparisonTool.kt.gz) · [시험 DB 비밀번호를 가린 당시 Python 소스](results/was-scaleout-226/published/was-scaleout-comparison.py.gz)

최종 실행 이미지 ID는 `sha256:b0b81634f72153e99a757286da6cc3d64cca39e9ace82e51bdde094150d8166e`다. Kotlin 소스 SHA-256은 `39d35bbf6736aa6d55beb981b8242d2fa79fa2acdf5dba26b3abbecde9814d9b`, Python은 `2a5df2e18ff15440700fad3ddfa7b9e45ca52c00bd3b9994bc7c7ad4294c8f92`다. 이미지 내부 시험 클래스 7개도 검증했다. 모든 시험 컨테이너·볼륨·네트워크가 정리됐으며, 이미지와 원시 자료는 보존했다.
