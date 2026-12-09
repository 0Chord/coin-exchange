# 공개 시세 WebSocket #243 검증

BTC-USDT 브라우저는 같은 WAS의 `/api/trading/v3/market-data/ws`에서 공개 호가와 봉을 구독한다. 첫 프레임은 구독 승인이다. 이후에는 기존 메모리 호가와 PostgreSQL 커밋 봉으로 만든 채널별 전체 스냅샷이 도착한다. 기존 GET은 같은 읽기 경로의 결과를 기존 형식으로 반환한다.

호가는 100ms 간격, 봉은 500ms 간격으로 활성 구독의 조회 결과를 공유한다. 한 연결에는 채널별 미전송 값 한 개를 두고 새 스냅샷으로 교체한다. 연결마다 별도 송신기가 있으며, Tomcat 동기 쓰기 기한은 2초다. JDBC 읽기 응답도 2초까지 기다린다. 기한을 넘기면 봉은 `unavailable`을 내보내고, 이미 실행 중인 JDBC 작업이 실제로 끝날 때까지 새 읽기를 쌓지 않는다.

## 기능 확인

- 실제 WAS와 자금·매칭 각 1노드, PostgreSQL에서 구독 승인 뒤 유효한 빈 호가를 받았다. 지원하지 않는 봉 주기를 거절한 뒤 같은 구독으로 호가를 이어받았다. 다른 Origin의 연결은 403이었다.
- 지정가 3개 중 1개가 체결됐을 때 GET과 WebSocket의 같은 순번에서 잔량 2개와 봉 거래량 1개를 확인했다. 미커밋 거래량 999는 새 연결에도 나오지 않았다. DB를 일시 정지한 동안 봉은 `unavailable`이 됐고, HTTP에서 잔량을 취소하자 호가는 이어서 비었다. DB 복구와 소켓 재접속 뒤에도 봉 거래량은 1개였다.
- 제어한 조회 지연으로 구독 교체 전 봉 생략, 읽기 기한 초과 뒤 중복 JDBC 작업 방지와 복구를 확인했다. 멈춘 가짜 송신기에 100번을 붙잡아 둔 동안 정상 100개 송신기는 101~103번을 받았고, 느린 송신기는 재개 뒤 103번만 이어서 받았다. 가짜 쓰기 기한 초과를 발생시키면 그 연결은 닫혔고 정상 연결은 104번을 받았다.

## 짧은 비교

같은 로컬 JDK 25 WAS·자금 1노드·매칭 1노드·PostgreSQL에서 준비 입력 10건 뒤 매 100ms에 주문 하나를 보내고 세 구간을 비교했다. 각 구간 입력은 같은 가격·같은 수량으로 20건이었다. 기존 요청 토큰 보관 한도에 맞춰 10건마다 수신한 주문 결과를 실제 HTTP ACK로 확인했다. 정상 100개는 모두 마지막 호가를 받았다.

| 실제 WebSocket | 정산 | 정산 관측 TPS | 접수 p95 / p99 | 정산 p95 / p99 | 호가 수신 p95 / p99 | 봉 수신 p95 / p99 | 봉 읽기 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 없음 | 20/20 | 10.40 | 12.15 / 15.38ms | 34.58 / 35.92ms | — | — | 0 |
| 정상 1개 | 20/20 | 10.22 | 28.87 / 42.42ms | 53.16 / 53.26ms | 163.63 / 163.63ms | 587.79 / 587.79ms | 5 |
| 정상 100개와 청취를 멈춘 1개 | 20/20 | 10.37 | 31.85 / 48.75ms | 62.64 / 63.31ms | 190.72 / 190.72ms | 569.50 / 569.50ms | 5 |

접수는 제출부터 HTTP 응답까지, 정산은 제출부터 자금 결과 순번을 10ms 간격으로 관측할 때까지다. 소켓 지연은 실제로 도착한 순번을 대상으로 제출부터 수신까지 계산했다. 정상 1개 구간에서 호가 16개와 봉 5개, 100+1 구간에서 호가 17개와 봉 5개를 관측했다. 전체 스냅샷을 교체하므로 구독자는 모든 중간 순번을 받을 필요가 없다.

봉 읽기는 같은 주기의 구독자가 1개에서 101개로 늘어도 해당 구간에서 5회였다. 구독한 구간의 접수와 정산 지연은 기준선보다 길었다. 한 호스트에서 실행한 짧은 고정 입력이며, 최대 처리량이나 네트워크 쓰기 정체에 도달하는 시간을 측정하는 시험은 아니다. 브라우저 실거래를 연결한 합류 검증은 #244와 두 변경을 함께 적용한 환경에서 진행한다.

```sh
./gradlew -p "$(git rev-parse --show-toplevel)" :app-api:test \
  --tests '*MarketDataWebSocketHandlerTest*' \
  --tests '*SplitFundsTradingHttpTest.*WebSocket*' \
  --tests '*OrderQueryHttpTest.*봉*'
```

## Redis를 통한 두 WAS 검증

JDK 25에서 공급 WAS 한 대와 같은 앱을 기동한 전달 WAS A·B를 서로 다른 HTTP 포트로 연결했다. 실제 자금·매칭 각 1노드, PostgreSQL 16 및 Redis 7.4 컨테이너를 사용했다. A·B는 매칭 Archive를 열지 않으며, 기동 후 DataSource에서 JDBC 연결을 요청하면 테스트가 해당 요청을 세고 차단한다.

세 WAS에 `exchange.market-data.redis-url`을 지정하고 공급 WAS에 `exchange.market-data.redis-publisher=true`를 지정한다. 공급 WAS는 500ms 주기로 커밋된 봉의 반영 위치를 확인하고, 순번이나 시간 창이 바뀌면 전체 창을 다시 읽는다. 공급 WAS는 마켓과 주기별 최근 200구간을 새 봉 키에 게시한다. REST는 요청의 마켓과 주기 하나를 읽어 1~200구간을 제공하고, WebSocket은 선택한 주기의 60구간을 보낸다. Redis를 설정한 공급·전달 WAS는 차트 요청을 Redis에서 처리한다.

| 입력 | 관측 결과 |
|---|---|
| HTTP 지정가 3개 접수 후 상대 주문 1개 체결 | A·B 모두 호가 순번 2, 매도 잔량 2개, 봉 거래량 1개와 최근 체결가 100을 반환했다. |
| PostgreSQL 컨테이너를 일시 정지하고 잔량을 HTTP로 취소 | A·B 모두 봉에 조회 불가를 받으면서 호가 순번 3에서 잔량이 0개로 바뀌었다. PostgreSQL을 재개하자 봉 순번 3을 받았다. |
| Redis를 일시 정지하고 새 매도 주문 1개 접수 | A·B 모두 호가와 봉에 조회 불가를 받았다. 주문 접수는 HTTP 202를 반환했고, 공급 WAS에서 주문이 대기 상태로 반영됐다. |
| 공급 WAS 종료, Redis를 빈 캐시로 재시작 | 새 구독은 호가와 봉에 준비 중을 받았다. 공급 WAS를 다시 켜자 A·B 모두 순번 4, 매도 잔량 1개, 봉 거래량 1개와 체결가 100으로 돌아왔다. |
| A의 WAS 종료 후 B에 새 WebSocket 연결 | B가 순번 4 전체 스냅샷을 반환했다. A·B의 기동 후 JDBC 연결 요청은 각각 0건이었다. |

WAS들을 같은 호스트에서 실행하고 포트와 연결을 분리했다. Redis에 지속 저장을 설정하지 않아 재시작 직후 키 수가 0인지 확인했다. Docker가 재시작 시 임의 포트를 새로 배정할 수 있어 테스트 Redis는 같은 호스트 포트를 유지하며, 재시작 뒤 실제 매핑도 확인했다. 시험은 단일 마켓의 장애 회복을 검증한다.

Redis 쓰기를 시세 유효기간보다 오래 막았다가 풀어도 이전 스냅샷이 돌아오지 않는지 확인했다. 키의 만료 시각은 공급 WAS가 원본을 읽기 시작한 시각에서 3초 뒤로 고정한다. 이 만료 시각은 Redis가 평가하므로 공급 WAS와 Redis의 시계 차이가 실효 유효기간에 반영된다. JSON `null`, 다른 조회 종류의 상태 코드, 필드가 빠진 정상 데이터는 `QUERY_INCONSISTENT`로 응답한다.

```sh
./gradlew -p "$(git rev-parse --show-toplevel)" :app-api:test \
  --tests '*SplitFundsTradingHttpTest.*두 WAS는 JDBC 없이 Redis*' \
  --tests '*SplitFundsTradingHttpTest.*만료된 지연 쓰기*' --console=plain
```

## PostgreSQL 중단 중 공개 시세 WAS 기동 (#251)

기존 `app-api` 실행 설정에서 다음 값을 전달 WAS에 지정한다. 자금 계보와 허용 마켓은 Redis에 게시하는 공급 WAS 설정에 맞춘다.

| 설정 | 값 |
|---|---|
| `exchange.market-data.delivery-only` | `true` |
| `exchange.market-data.redis-url` | 공급 WAS가 사용하는 Redis URL |
| `exchange.order-query.funds-lineage-high` · `exchange.order-query.funds-lineage-low` | 공급 WAS의 자금 계보 |
| `exchange.order-query.supported-markets` | 허용 마켓 ID 목록 |

전달 WAS는 공개 호가, 최근 체결가, 봉 GET과 `/api/trading/v3/market-data/ws`를 제공한다. 주문·잔고와 관리자 요청은 거래 WAS로 보낸다. 전달 WAS에는 JDBC 연결 풀, Flyway, Aeron 및 Kafka 원장 작업을 등록하지 않는다. Redis 공급 WAS는 기존 거래 실행 설정과 `exchange.market-data.redis-publisher=true`를 사용한다.

PostgreSQL 중단 중에도 매칭 Archive가 건강하면 호가가 갱신된다. 공급 WAS가 PostgreSQL에서 최근 체결가나 봉을 읽을 수 없으면 준비 중 또는 조회 불가가 전달된다. 공급이 재개되면 열린 소켓과 GET에서 최신 순번을 확인할 수 있다.

```sh
./gradlew -p "$(git rev-parse --show-toplevel)" :app-api:test \
  --tests '*SplitFundsTradingHttpTest.*PostgreSQL이 멈춘 동안 공개 시세 WAS 두 대가 새로 기동한다*' \
  --tests '*SplitFundsTradingHttpTest.*두 WAS는 JDBC 없이 Redis*' --console=plain
```

### #251 실행 결과

PostgreSQL 16 컨테이너를 종료한 뒤 공개 WAS A와 B가 서로 다른 포트에서 기동했다. A·B의 기동부터 요청 처리까지 JDBC 연결 시도는 각각 0건이었다. B가 주문 취소 후 호가 순번 3을 받는 동안 A를 교체했고, 교체된 A의 첫 정상 호가도 순번 3이었다. 봉과 최근 체결가는 DB 중단 중 503을 반환했고, DB 재기동 뒤 두 WAS에서 순번 3까지 반영됐다. 빈 Redis를 재기동하고 공급 WAS가 다시 게시한 뒤 GET과 WebSocket도 복구됐다.

같은 호스트에서 BTC-USDT, 자금·매칭 각 1노드, Redis 7.4로 부하를 비교했다. 같은 지정가 주문을 100ms 간격으로 조건별 20건씩 두 번 보냈고, 공개 WAS 1·2대에 각각 총 WebSocket 100개와 차트 GET 20건을 넣었다. 모든 구간에서 주문 20건이 접수·정산됐다. 공개 조회 구간의 GET이 모두 성공했고 100개 소켓이 마지막 호가와 봉을 받았다. Redis GET은 1대에서 52·53회, 2대에서 83·83회였다. 두 회차의 로컬 관측이며 최대 처리량은 별도 부하에서 측정해야 한다.

로컬 앱 테스트 37건, 운영 구조 검사 9건, ktlint와 CI 테스트 분류 검사를 통과했다. 교체 A의 첫 정상 프레임 검증을 추가한 뒤 해당 통합 테스트와 test ktlint를 다시 통과했다.
