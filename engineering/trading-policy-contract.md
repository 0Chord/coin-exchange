# 거래 정책의 저장 및 실행 계약

[설계 개요와 주문 예시](trading-policy-design.md)　[복구 및 검증 기준](trading-policy-verification.md)

`3560d256d02a`에서 출발한 설계상의 계약이다. 실제 테이블과 전송 형식, API 경로는 [운영 가이드](trading-policy-admin.md)를 우선한다. 제안과 달라진 부분은 [구현과 검증 결과](trading-policy-evidence.md)에 기록했다.

## 1. PostgreSQL 관계

운영 스키마 `trading_policy`를 주문 조회용 `order_query`와 분리한다. 같은 PostgreSQL 인스턴스를 사용해도 쓰기 권한과 트랜잭션은 분리한다. 모든 키와 참조에 거래소 범위 `venue_id`를 포함한다. 아래 표에서는 반복을 줄이기 위해 생략했다.

- 자산, 마켓, 사용자의 ID는 기존 식별자를 보존한다. 신규 수치 키와 버전은 양의 `bigint`다. 미배정 회원의 최초 버전만 0이다.
- 가격과 금액은 호가 자산의 최소 단위, 수량은 기초자산의 최소 단위로 저장한다. API와 파일에서도 부동소수점 숫자를 받지 않는다.
- 아래의 `P`는 여러 마켓을 함께 발행하는 버전이다. 같은 P 안의 행을 연결할 때는 복합 외래 키에 P까지 포함한다. 활성 버전은 자금 엔진의 적용 사실로 정한다.

### 자산, 마켓과 실행 배치

마켓은 거래쌍을 식별한다. 운영자가 호가나 한도를 바꾸면 같은 마켓에 다음 발행본의 행이 생긴다. 아래 관계도에서는 한 마켓이 기초자산과 호가 자산을 각각 하나씩 참조한다.

```mermaid
erDiagram
    direction LR
    topology_release ||--o{ policy_release : "구성"
    policy_release ||--|{ market_rule : "발행"
    asset ||--o{ market : "자산 쌍"
    market ||--o{ market_rule : "거래쌍"
    market_rule }o--|| tick_table : "호가표"
    tick_table ||--|{ tick_band : "구간"
    market_rule }o--|| limit_table : "한도표"
    limit_table ||--|{ order_limit : "유형"
    market_rule ||--|{ allowed_order : "주문 조건"
```

한도표는 주문 유형과 방향에 따라 여러 행을 가진다. 호가표와 한도표 모두 발행본 안에서 공유할 수 있다.

| 관계와 기본 키 | 필드와 제약 |
| --- | --- |
| `asset(asset_id)` | `scale` 0~18. 같은 자산이 여러 마켓의 기초자산 또는 호가 자산이 돼도 단위는 하나다. 발행 후 ID와 단위를 수정하거나 재사용하지 않는다. |
| `market(market_id)` | `base_asset_id`와 `quote_asset_id`는 서로 다른 자산을 참조한다. 두 자산의 순서쌍은 유일하다. `execution_step`은 양수이며 최초 발행 후 고정한다. |
| `topology_release(C)` | `parent_c`, 자금 계보, 실행물과 스키마 지문, 자원 한도, 정규화한 구성 바이트와 지문을 보존한다. |
| `market_assignment(C,market_id)` | `ordinal`, 매칭 계보, `ownership_epoch`, 마켓 최초 등록 버전. 구성 안에서 순번은 유일하며 기존 행은 후속 구성에서도 동일하다. |
| `policy_release(P)` | `parent_p`, 대상 C와 지문, 기본 등급 ID, 형식과 계산 규칙 버전, 정규 바이트, SHA-256, 작성자, 승인자, 사유와 시각. 최초 발행만 부모가 없다. |
| `asset_rule(P,asset_id)` | 표시명, 신규 거래 허용 상태. 한쪽이라도 중지되면 관련 마켓 모두 신규 주문을 막는다. |
| `market_rule(P,market_id)` | 상태, 호가표와 한도표 ID, 수수료표 ID와 버전, `market_revision`, `entry_step`, 시장가 보호 폭. 대상 C에 속한 모든 마켓에 정확히 한 행이 필요하다. |
| `allowed_order(P,market_id,type,side,tif)` | 신규 접수 가능한 주문 조합. 실행물이 지원하는 조합만 허용한다. 기존 거래에서 허용한 주문 방식을 초기값으로 옮긴다. |

`PREPARING`은 새 마켓의 준비 상태다. `OPEN`에서 신규 주문을 허용한다. `CANCEL_ONLY`에서는 신규 접수만 닫는다. 미결 주문, 미전달 입력, 미정산 결과와 미반환 예약이 모두 0임을 확인한 뒤 `RETIRED`로 전환한다. 과거 ID와 조회 이력은 남긴다. 중지된 자산을 재개해도 개별 마켓의 중지는 자동 해제하지 않는다.

### 호가 구간과 주문 한도

| 관계와 기본 키 | 필드와 제약 |
| --- | --- |
| `tick_table(P,table_id)` | 호가 자산 ID. 같은 원화 표를 여러 마켓이 참조할 수 있다. |
| `tick_band(P,table_id,from_atoms)` | 양의 `from_atoms`, `tick_atoms`. 하한은 포함하고 다음 하한은 제외한다. 마지막은 상한이 없다. 고정 호가 t는 첫 하한과 간격을 모두 t로 둔다. |
| `limit_table(P,limit_id)` | 호가 자산 ID. 시장별로 적용할 한도표를 지정한다. |
| `order_limit(P,limit_id,type,side)` | `min_amount`, `max_amount`. 양끝을 포함한다. 무제한은 명시적으로 둘 다 비운 행이다. 한쪽만 비거나 행이 빠지면 발행을 거부한다. |

마켓별로 허용한 주문 유형과 방향에 한도 행이 정확히 하나 있어야 한다. 호가표와 한도표의 호가 자산은 마켓과 일치해야 한다. 최초 한도는 등록 문서의 `orderRules`에서 읽는다. 아래 [원화 예시](examples/krw-markets.json)는 5,000원부터 10억 원까지 허용한다. 기존 무제한 마켓은 한도가 비어 있는 행을 만든다. 한도는 1회 주문 금액에만 적용한다.

| 공개 값 | BTC-KRW | PEPE-KRW |
| --- | ---: | ---: |
| 기초자산 소수 자릿수 | 8 | 0 |
| KRW 소수 자릿수 | 8 | 8 |
| 최초 체결 단위 q | 1사토시 | 1개 |
| 최초 입력 간격 s | 1사토시 | 1개 |
| 현재 원화 표로 정산 가능한 첫 가격 | 100원 | 0.00000001원 |
| 예시 단가 | 100,000,000원 | 0.00006원 |
| 이 단가에서 5,000원을 충족하는 최소 수량 | 5,000사토시 | 83,333,334개 |

최초 등록과 후속 발행 모두 [`OrderRules`](../domain-market/src/main/kotlin/com/exchange/core/market/OrderRules.kt)로 구간과 금액을 검증하고 [`MarketDefinition`](../domain-market/src/main/kotlin/com/exchange/core/market/MarketDefinition.kt)에서 부분 체결 대금의 정밀도를 검사한다. 원화라는 심볼로 정책을 선택하지 않는다.

1. `U = 10^baseScale`로 둔다. `q > 0`, `s > 0`이고 `s % q = 0`이어야 한다.
2. 하한은 오름차순이며 각 하한은 그 구간 간격의 배수다. 다음 간격은 이전 간격의 정수 배수다. 한 구간에서 허용하는 가격은 해당 간격의 양의 배수다.
3. 각 마켓에서 `(tick × q) % U = 0`인 첫 구간부터 사용한다. 그 뒤 모든 구간이 정확히 나뉘어야 한다. 앞에서 제외한 구간과 첫 허용 가격을 승인 전에 보여 준다. 유효 구간이 없으면 거부한다.
4. 각 한도는 `0 < min ≤ max`를 만족한다. 지정가 p에서 한 입력 간격의 대금은 `c = p × s ÷ U`다. 가능한 칸 수는 `ceil(min ÷ c)`부터 `floor(max ÷ c)`까지다. 실제 수량과 대금이 표현 가능한 유효 주문이 존재하는지 검사한다. 기존 최저가 한 칸의 대금 상한 검사도 유지한다.
5. 중간 곱과 올림은 정수로 정확하게 계산한다. 발행 검사에는 큰 정수를 쓸 수 있다. 실제 수량, 금액과 수수료 포함 예약액은 각각 `Long`에 들어와야 한다. 무제한도 표현 범위는 지킨다.
6. 시장가 보호 폭은 `null`이면 비활성, 0~9,999bp면 활성이다. 허용 주문 목록과 모순되면 거부한다. 매도 평가에는 최우선 매수가, 매수 평가에는 최우선 매도가를 쓴다. 보호 경계는 기존 정수 비교식을 유지한다.

### 수수료와 회원 등급

회원 A의 매매 수수료를 찾으려면 두 가지가 필요하다. A에게 적용하는 등급과 거래할 마켓의 요율표 버전이다. 자금 엔진은 아래 관계를 미리 읽을 수 있는 형태로 보관한다. 주문마다 조인하지 않는다.

```mermaid
erDiagram
    direction LR
    change_request ||--o{ member_assignment : "배정 결과"
    member_assignment }o--o| tier : "배정 등급"
    tier ||--o{ tier_rule : "등급 정의"
    tier_rule }|--|| policy_release : "발행"
    tier ||--o{ fee_rate : "등급별 요율"
    fee_rate }|--|| fee_schedule : "수수료표"
    fee_schedule ||--o{ market_rule : "적용"
```

| 관계와 기본 키 | 필드와 제약 |
| --- | --- |
| `tier(tier_id)` | 영구 식별자와 유일한 코드. 이름 변경이나 등급 추가에 JVM enum 변경이 필요하지 않다. |
| `tier_rule(P,tier_id)` | 표시명과 신규 배정 허용 여부. 발행본의 기본 등급은 이 표의 배정 가능한 행 하나를 참조한다. |
| `fee_schedule(schedule_id,version)` | 상품 `SPOT`, 계산 규칙 버전, 요율표 지문. 이미 발행한 버전의 내용을 바꾸지 않는다. |
| `fee_rate(schedule_id,version,tier_id)` | maker와 taker 요율을 각각 0~1,000,000ppm으로 저장한다. 1,000ppm은 0.1%다. |
| `member_change(change_id,user_id)` | 직전 회원 버전, 새 버전, 대상 등급 또는 명시적 기본 복귀, 변경 근거. 하나의 변경에서 회원 중복 금지. |
| `member_assignment(user_id,member_revision)` | 실제 적용한 변경 ID, 적용 당시 P, 등급 또는 기본 복귀, 자금 로그 위치. 적용 전 요청은 이 이력에 들어가지 않는다. |
| `member_current(user_id)` | 적용 이력에서 다시 만들 수 있는 현재 배정 조회본. 주문 접수 경로에서는 조회하지 않는다. |

모든 사용 가능한 등급에 대해 마켓별로 요율 한 쌍이 있어야 한다. 같은 요율표를 참조하는 여러 마켓은 같은 버전을 공유한다. 마켓별 예외는 다른 요율표를 연결한다. 누락을 0%로 처리하지 않는다. 새 등급을 허용하려면 모든 해당 마켓의 요율을 한 발행본 안에서 완성한다.

**미배정**과 **누락**을 구분한다. 자금 엔진은 초기 회원 목록과 등급 이력의 시작점을 검증한다. 그 뒤 배정 이력이 없는 유효 계정에만 버전 0과 기본 등급을 적용한다. 비어 있는 스냅샷이나 끊어진 회원 변경 로그에는 이 규칙을 적용하지 않는다.

- 개인 배정은 회원별 직전 버전을 비교하고 정확히 1 증가시킨다. 기본 복귀도 버전과 복귀 사실을 보관한다. 명시적으로 배정한 회원은 기본 등급이 바뀌어도 기존 배정을 유지한다.
- 등급 폐지는 신규 배정 중지, 잔여 회원 재배정, 등급 제거 순서로 진행한다. 이미 배정된 회원이 있으면 그 등급의 요율도 유지한다. 한 명령으로 함께 이전할 때는 변경 후 참조 수와 기본 등급을 먼저 검사한다.
- 대량 변경은 상한 안에서 하나의 명령으로 전부 적용하거나 전부 거절한다. 여러 배치로 나누면 각 배치의 적용 위치가 다르다는 사실을 운영 화면에 표시한다. 자동 승급 점수 산식은 이번 범위에서 정하지 않는다.

## 2. 운영자가 발행한 내용과 실제 적용 결과

### 쓰기 경계

| 관계와 기본 키 | 필드와 제약 |
| --- | --- |
| `policy_draft(draft_id)` | 기준 C와 P, 편집 버전, 작성자와 변경 사유. 같은 초안의 동시 수정은 편집 버전으로 감지한다. |
| `change_request(change_id)` | 대상 계보, 작업 종류, 요청 본문 지문, 기대 C와 P, 대상 P 또는 회원 변경, 요청자와 승인자. 같은 ID와 다른 본문은 충돌이다. |
| `policy_outbox(lineage,change_seq)` | 유일한 `change_id`, 이전 확정 번호와 지문, 봉인한 명령 바이트와 지문, 전송 상태, 임대 기한과 시도 횟수. |
| `policy_decision(lineage,change_seq)` | 명령 ID와 지문, 확정 결과, 실제 적용 전후 C와 P, 자금 로그 위치, 변경 회원과 결과 지문. 같은 키의 다른 결과는 저장 금지. |
| `publication_progress(lineage,consumer)` | 소비자가 검증하고 반영한 연속 위치와 버전, 지문, 오류. 공개 게시와 개인 조회의 진행도를 구분한다. |

1. **발행** 시 초안과 참조 버전을 잠근다. 비교 대상, 변경 전후 값, 영향을 받는 마켓 수, 등급별 요율 누락, 조정된 첫 호가를 검증한다. 같은 DB 트랜잭션에서 모든 발행 행과 실행 바이트를 봉인한다. 발행 후에는 하위 행 추가도 차단한다. 정책 P는 부모보다 커야 한다. 같은 부모의 다른 발행본은 먼저 적용한 하나만 유효하며, 나머지는 현재 P에서 변경점을 다시 검토한다. 수정, 삭제, 전체 비우기 권한은 부여하지 않는다.
2. **적용 요청** 시 관리 API가 계보별 순번 행을 잠근다. 직전 결과를 확인한 뒤 요청, 회원 변경, 감사 이력과 발송 의무를 한 번에 커밋한다. 연속 번호는 동일 트랜잭션의 행 갱신으로 부여한다. 롤백 때문에 번호에 구멍을 남기지 않는다. 관리자 요청은 계보당 한 건만 미확정으로 둔다. 초안 작성과 주문은 계속 가능하다.
3. **전달**은 커밋 뒤에 한다. 여러 WAS 중 임대권을 얻은 작업자가 보낸다. 전송 중 DB 잠금을 유지하지 않는다. 이 목록이 트랜잭셔널 아웃박스다. 작업자는 전용 관리 연결로 자금 클러스터에 보내고 로그에서 확정된 결과를 기다린다. 기존 Kafka 원장 토픽은 정책 적용 순서를 결정하지 않는다. 임대가 겹쳐도 자금 엔진이 같은 순번과 본문을 한 번만 처리한다. DB에 대기 중인 상태만 보고 활성화를 재실행하지 않는다.
4. **결과 반영**은 자금 로그의 확정 결과를 기준으로 한다. `policy_decision`, 적용된 회원 이력과 현재값, 발송 완료를 한 DB 트랜잭션에 남긴다. 발행 전용 계정과 결과 반영 전용 계정을 분리한다. 활성화 이후 조회 오류는 별도 상태로 기록한다.

### DB에서 자주 읽는 경로

| 용도 | 접근 키 |
| --- | --- |
| 발행본 구성 | `(P, market_id)`, `(P, table_id, from_atoms)` 순서로 읽는다. 기준 C와 모든 규칙을 동일한 트랜잭션에서 검증한다. |
| 등급 폐지 영향 | `member_current(tier_id, user_id)`와 `market_rule(P, schedule_id, version)`으로 대상 회원과 마켓을 확인한다. 확정 직전에는 자금 엔진의 실제 참조 수가 기준이다. |
| 회원 이력과 사후 대사 | `(user_id, member_revision)`과 `(change_id, user_id)`로 배정 근거를 추적한다. 과거 주문 조회는 해당 주문의 실제 조건을 읽는다. |
| 재전송과 장애 대응 | `(lineage, change_seq)` 유일 키와 미완료 요청만 포함한 인덱스를 둔다. 확정 후 같은 ID에 다른 지문을 허용하지 않는다. |

### 관리 API

다음 경로는 새 계약이다. [기존 마켓 등록 API](../app-api/src/main/kotlin/com/exchange/core/api/market/api/MarketConfigurationController.kt#L22-L53)는 이관 검증과 구버전 조회에 남긴다. 새 운영 경로를 켠 후 두 방식이 동시에 같은 대상의 설정을 변경할 수 없게 한다.

| 요청 | 의미 |
| --- | --- |
| `PUT /api/admin/policy-drafts/{id}` | 기준 C와 P, 편집 버전, 변경 행과 사유를 받는다. 원화 금액은 최소 단위 정수 문자열이다. |
| `POST /api/admin/policy-drafts/{id}/validate` | 유효 호가표, 예시 주문 판정, 자원 상한, 영향을 받는 거래쌍과 회원 수를 제공한다. 쓰기 효과는 없다. |
| `PUT /api/admin/policy-releases/{P}` | 승인할 초안 버전과 검증한 지문을 지정한다. 변경된 초안은 다시 검토한다. |
| `PUT /api/admin/policy-changes/{id}` | `POLICY`, `MEMBERS`, `POLICY_WITH_MEMBERS`, `ADD_MARKETS` 중 하나를 요청한다. 기대 버전과 본문 지문을 받는다. 관리 요청을 접수하면 202를 반환한다. |
| `GET /api/admin/policy-changes/{id}` | 대상, 적용 전후 버전, 처리 순번, 자금 로그 위치, 공개 진행도, 거절 또는 미확인 사유를 반환한다. |
| `PUT /api/admin/policy-changes/{id}/abort` | 적용 전 준비 작업의 폐기를 요청한다. 최종 결과는 먼저 확정된 명령이 결정한다. |

관리자 권한은 편집, 승인, 배포, 회원 배정, 이력 조회로 나눈다. [현행 등록 API](market-configuration-management.md)는 기능을 켜면 인증 없이 호출할 수 있다. 배포 권한을 일반 주문 연결에 노출하지 않는다. 현행 설정 플래그만으로 관리자 신원을 확인할 수 없다. 신원과 권한을 검증할 수 없는 운영 환경에서는 관리 쓰기를 열지 않는다. 정책표에는 SQL, 스크립트, 임의 평가식을 저장하지 않는다.

### 변경 명령과 확정 순서

정규 바이트는 도메인 구분자, 형식 번호, 계산 규칙 번호, 대상 계보, 기대 구성과 부모, 내용 순으로 만든다. 정수는 폭과 바이트 순서를 고정하고, UTF-8 문자열은 길이를 먼저 쓴다. 누락과 0은 다른 태그로 구별한다. 식별자는 UTF-8 바이트 순서, 가격은 숫자 순서로 정렬한다. 등록 시각과 SQL 반환 순서는 지문에 관여하지 않는다.

전체 발행본 지문, 회원 변경을 포함한 명령 지문, 원주문에 결속한 조건 지문은 각각 다른 입력을 쓴다. 지문은 SHA-256으로 계산한다. 봉인한 원문도 보존한다. 공개 목록은 개인 배정을 제외한 공개 필드의 지문을 별도로 쓴다.

| 자금 로그 입력 | 검사와 반영 |
| --- | --- |
| `Begin` | 전송 권한과 적용 대상, 직전 처리 번호와 지문, 신규 순번, ID, 전체 길이, 조각 수와 해시를 검사한다. 준비 공간은 한 묶음으로 제한한다. |
| `Part` | 준비 ID와 인덱스, 조각 길이와 지문을 대조한다. 재전송한 같은 조각은 무시한다. 충돌한 조각을 덮어쓰지 않는다. 진행 상태는 수신 비트맵으로 남긴다. |
| `Seal` | 전체 내용과 해시를 확인하고 후보를 만든다. 한 번에 처리할 규칙 수와 회원 수를 제한한다. 큰 후보는 정해 둔 개수씩 로그 명령으로 나눠 검증한다. |
| `Commit` | 현재 C, 부모 P, 명령 순번, 기대 회원 버전, 변경 후 등급 참조 수, 실행물 지원 범위와 용량을 다시 대조한다. 성공하면 정책과 회원 변경을 한 상태 전이로 반영한다. |
| `Abort` | 일치하는 미확정 준비본만 폐기한다. 확정된 적용은 취소할 수 없다. 작업자의 타임아웃으로 엔진 상태를 지우지 않는다. 이미 일부 매칭 그룹이 구조를 반영한 마켓 추가는 같은 계획으로 완료한다. |

설정 변경은 기존 주문 배치와 독립된 명령이다. [한 배치의 순회](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitAdmissionBatch.kt#L35-L56) 중간에 정책을 교체하지 않는다. 로그 위치가 같은 주문은 배치 인덱스를 함께 사용한다. 승인 순번은 업무상 거절과 운영 명령을 세지 않으므로 정책의 효력 기준으로 쓸 수 없다.

- 마지막 확정 상태는 `(changeSeq, changeId, commandHash, outcome, logPosition)`이다. 기대 순번보다 큰 번호가 오면 누락 명령부터 요구한다. 같은 최종 번호와 요청이면 같은 결정을 돌려준다. 내용이 다른 재사용은 거부한다. 더 오래된 번호는 재실행하지 않고 영구 이력을 조회한다.
- 누락 조각, 일시적 용량 부족이나 통신 장애는 미확정이다. 승인된 명령의 영구적인 검증 실패는 `REJECTED`로, 폐기는 `ABORTED`로 확정한다. 두 결과 모두 처리 번호만 전진한다. 유효한 명령에 속하지 않는 요청이나 잘못된 조각이 순번을 소비할 수 없다.
- 화면은 `REGISTERED → PREPARING → APPLIED → PUBLISHED`를 구분한다. 응답을 놓치면 `UNCONFIRMED`로 보여 주고 자금 엔진의 최종 결정을 조회한다. 회원만 바뀌면 본인 조회 반영으로 게시를 완료한다. 새 P가 기존 공개본을 앞지르면 중간 버전의 적용 이력은 남기고 최신 검증본만 게시할 수 있다.
- 예정된 시각에 바꾸려면 발행 작업자가 그 시각 이후 적용을 요청한다. 실제 효력 시점은 확정 순서다. 노드마다 벽시계를 읽고 정책을 교체하지 않는다.

## 3. 주문 접수와 정산

### 클라이언트와 WAS

[기존 주문 요청](../app-api/src/main/kotlin/com/exchange/core/api/trading/api/BoundedTradingOrderRequest.kt#L13-L26)에는 `userId`와 `expectedConfigurationVersion`이 있다. 본인 등급과 수수료를 쓰는 환경에서는 인증된 사용자를 주문 및 채널 소유자와 대조한다. 서버가 인증한 사용자만 권한의 근거가 된다. 회원 등급이나 요율을 주문 본문에서 받지 않는다.

| 계약 | 주요 필드와 동작 |
| --- | --- |
| 공개 `GET /api/trading/v3/markets`의 후속 표현 | C, 공개 P와 공개 지문, 마켓별 `marketRevision`, 자산 단위, 실제 유효 호가 구간, 한도, 체결 최소 단위와 신규 수량 간격, 허용 조건, 보호 폭, 상태를 제공한다. |
| 신규 `GET /api/trading/v3/me/markets/{id}/terms` | 인증한 사용자의 등급, 회원 버전, 시장 적용 버전, 요율표 버전, 두 요율과 확인 위치를 같은 시점의 조회본에서 제공한다. 개인 캐시를 공유하지 않는다. 신규 주문 때마다 이 API를 호출할 필요는 없다. |
| `POST /api/trading/v3/markets/{id}/orders`의 신규 계약 | 기존 토큰, 주문 필드와 C에 `expectedMarketRevision`과 `expectedMemberRevision`을 추가한다. 새 계약에서는 둘 다 필수다. 화면에서 확인한 버전을 전송한다. |
| 승인과 거절 영수증 | 기존 결과와 함께 적용 당시 C, P, 시장 적용 버전, 회원 버전과 판정 근거를 보관한다. 승인에는 주문 ID, 승인 순번과 실제 수수료 조건을 연결한다. |
| 취소 | 원주문과 사용자, 스트림과 토큰을 검증한다. 새 호가와 수수료, 회원 변경 번호를 요구하지 않는다. |

기존 응답을 해석하지 못하는 클라이언트가 있으므로 처음에는 요청 매체 버전으로 새 계약을 구분한다. 기존 `v3` 표현은 이전 형식으로 유지한다. 구형 응답으로 새 정책을 표현할 수 없다면 신규 주문에는 업그레이드를 요구한다. 이전에 저장한 요청의 재전송과 취소는 계속 처리한다.

### 자금 엔진의 판정 순서

1. 주문 형식과 호출자 권한을 확인한다. [요청 이력](../domain-trading/src/main/kotlin/com/exchange/core/trading/request/inbox/TradingRequestInbox.kt#L47-L75)에서 `userId, channel, epoch, sequence`와 최초 입력을 대조한다. 화면에서 보낸 기대 버전은 입력의 일부다. 서버가 결정하는 요율과 실제 적용 위치는 입력과 분리한다.
2. 동일 토큰과 동일 입력은 최초 결정을 반환한다. 다른 입력은 `REQUEST_CONTENT_CONFLICT`다. [수신 확인 후 폐기한 범위](../domain-trading/src/main/kotlin/com/exchange/core/trading/request/inbox/TradingRequestInbox.kt#L161-L188)는 `RETIRED_UNAVAILABLE`, 이전 epoch는 `FENCED_EPOCH`로 거절한다. 용량 검사, 마켓 정지, 회원 변경이나 WAS의 신규 마켓 준비 검사로 이 순서를 뒤집지 않는다.
3. 최초 요청만 기대 버전을 검사한다. 구조 C는 현재 버전이거나 해당 마켓이 존재하고 소유권, 단위와 스트림이 그대로인 검증된 선행 구성이어야 한다. 후자는 새 계약으로 확장할 규칙이다. 현재는 [현재 버전과 같은지](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsAdmission.kt#L40-L43) 검사한다. 다른 마켓의 추가로 기존 마켓의 유효한 주문까지 거절하지 않기 위한 변경이다.
4. 시장 적용 버전과 그 회원의 버전이 모두 같아야 한다. 다른 회원의 승급이나 무관한 시장 변경은 영향을 주지 않는다. 시장 실행 조건을 계산할 때 양쪽 자산 상태, 적용 등급과 기본 등급, 수수료표, 허용 조건, 유효 호가와 한도를 포함한다. 표시명만 바뀌면 시장 적용 버전은 유지한다. 발행 시 직전 P의 마켓별 실행 필드를 정규화해 비교한다. 차이가 있으면 새 P를 `market_revision`으로, 같으면 이전 값을 쓴다. 변경 승인 시 자금 엔진도 이 계산을 대조한다.
5. 새 주문 가능 상태, GTD 만료, 주문 유형, 원수량과 예산을 검사한다. 현재 P와 등급 배정에서 불변 `OrderTerms`를 만든다. [기존 예약 처리](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsAdmission.kt#L63-L92)와 같이 필요한 공간을 선점한 뒤 잔고, 최초 승인, 요청 영수증, 전달 의무와 원장 기록을 한 상태 변경으로 반영한다. 주문을 받아 놓고 전달 공간이 부족한 상태를 만들지 않는다.
6. 잘못된 호가, 원주문 한도 위반, 거래 중지 등 업무상 거절은 사유와 판정 버전을 남긴다. 발행본 자체의 등급·요율 누락은 무결성 오류다. 이 경우 임의 요율을 선택하지 않고 해당 범위의 신규 접수를 중지한다.

| 응답 | 저장한 최초 결과 | 재시도 원칙 |
| --- | --- | --- |
| 202 승인, 422 업무상 거절 | 있음 | 같은 토큰과 입력에 최초 영수증을 준다. 기존 외부 보호 모드의 응답 전 내구성 조건도 유지한다. |
| 신규 409 `POLICY_CHANGED` | 없음 | 미접수 확정에 한해 조건을 다시 조회하고 사용자 확인 뒤 미소비 순번을 쓴다. 이전 기대 버전은 다시 유효해지지 않아야 한다. 예전 요청을 최신 버전으로 자동 변경하지 않는다. |
| 409 토큰 충돌, 폐기, epoch 불일치 | 새 기록 없음 | 기존 처리를 조회한다. 미접수로 간주하지 않는다. |
| 429 용량 부족, 503 준비 실패 | 원인별 구분 | 미전달 또는 미접수가 명확할 때만 재시도한다. 결과가 불명확하면 같은 원문과 토큰을 유지한다. |
| 504 또는 연결 단절 | 미확인 | [보관한 최초 요청](../frontend/src/trading-client.ts#L368-L396)으로 다시 보낸다. 새 주문이나 새 토큰을 자동 생성하지 않는다. |

현재 [HTTP 상태 매핑](../app-api/src/main/kotlin/com/exchange/core/api/trading/api/BoundedTradingOrderController.kt#L112-L144)과 [게이트웨이의 거절 코드 목록](../app-trading-gateway/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/gateway/SplitFundsGatewayTransport.kt#L230), 압축 응답과 프론트의 재시도 분기를 함께 바꿔야 한다. 버전 불일치가 미접수임을 클라이언트가 명시적으로 구분할 수 있어야 한다.

### 주문 하나에 고정하는 근거

| 묶음 | 보존할 값 |
| --- | --- |
| 원본 식별 | 자금 계보, 마켓 배치와 소유권 세대, 승인 순번, 마켓 승인 순번, 최초 전달 순번, 사용자, 주문 ID와 원주문 |
| 출처 | C와 구성 지문, P와 발행본 지문, 시장 적용 버전, 회원 버전과 배정 방식, 판정 형식과 계산 규칙 버전 |
| 거래 단위 | 자산 쌍, 양쪽 scale, 체결 최소 단위 q. 검증된 배치에 한 번 저장하고 해당 주문에서 참조할 수 있다. |
| 실행 조건 | 선택한 주문 유형과 방향의 한도, 입력 간격 s, 허용한 주문 조건, 보호 폭. 원주문에는 해당 마켓의 구간표 전체를 포함한다. 지정가는 가격을 포함하는 구간의 간격을 대조하며, 시장가는 지정가를 검사하지 않는다. |
| 수수료 | 상품, 등급 ID, 요율표 ID와 버전, maker와 taker의 실제 ppm, 수수료 자산. 기존 주문은 당시의 등급 표기도 보존한다. |
| 초기 예약 | 최초 예약 자산, 원수량 또는 총예산, 최초 예약액과 수수료 예약액, GTD 만료 시각. 위 모든 불변 필드를 주문 식별자와 묶어 지문을 계산한다. |

최초 승인 원본은 변경하지 않는다. 변하는 정보는 현재 잔량, 수수료 나머지, 남은 예약액, 해제액과 처리 상태다. [전달할 최초 승인](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/dispatch/FundsOrderDispatch.kt#L10-L24), 활성 주문, 영수증, 취소, 결과의 각 참여자와 복구본이 같은 원본을 가리킨다. 블록 안의 중복을 제거할 수 있지만 블록 밖의 최신 정책에 의존하지 않는다.

FUNDS가 마켓과 회원의 결합, 실제 구간과 요율 선택을 책임진다. MATCHING은 승인 정보의 출처, 원주문과 선택 구간의 일치, 예약 산술, 스트림과 순번을 검사한다. 전체 회원표에서 등급을 다시 결정할 권한은 없다. 임의 발신자가 승인을 직접 주입할 수 없도록 역할별 인증과 전송 권한을 분리한다. 서로 다른 신뢰 영역을 통과할 때는 신뢰된 자금 발행자가 원본에 결속한 인증 증빙을 검증한 뒤에만 수락한다. 일반 해시를 인증 수단으로 쓰지 않는다.

### 체결과 수수료

주문서의 지정가 검증과 실제 체결 검증을 분리한다. 기존 [단위 검사](../domain-market/src/main/kotlin/com/exchange/core/market/MarketDefinition.kt#L56-L89)를 통째로 끄지 않는다.

1. 지정가는 자기 원가격이 선택 구간 안에 있고 간격에 맞아야 한다. 원수량은 s의 배수다. 한도는 수수료 제외 원대금으로 판정한다. 매수는 대금과 수수료를 예약하고 매도는 원수량을 예약한다.
2. 매칭은 기록한 시각에 만료될 GTD 주문을 먼저 처리한다. 가격과 시간 우선순위, maker의 최초 지정가와 실제 체결가의 일치, taker의 지정가 한계 또는 보호 범위를 검사한다. 각 체결량은 양측 잔량 이내이며 q의 양의 배수다. 잔량 0을 허용한다.
3. 시장가 매수는 예산 전액을 예약한다. 누적 대금에 당시 taker 요율을 적용한 수수료까지 예산 안에 드는 최대 q 배수를 찾는다. 시장가 매도는 첫 매수가와 원수량으로 접수 당시 한도를 검사한다. 매수자가 없으면 `NO_LIQUIDITY`, 한도 밖이면 `ORDER_AMOUNT_OUT_OF_RANGE`로 무체결 종료 후 전량 반환한다.
4. 시장가 보호 폭 b와 첫 반대 호가 r에 대해 매수는 `p × 10000 ≤ r × (10000 + b)`, 매도는 `p × 10000 ≥ r × (10000 − b)`를 만족해야 한다. r이 현재 신규 호가표 밖에 있어도 정상 maker면 유효하다. [기존 보호 계산](../domain-matching/src/main/kotlin/com/exchange/core/matching/command/ValidatedMarketOrder.kt#L18-L35)의 오버플로 처리를 유지한다.
5. 정산은 참여자마다 로컬 원승인과 전달된 원본을 대조한다. 단건, 다건, 0건, 취소와 만료에서도 같은 검사를 적용한다. 불일치가 하나라도 있으면 잔고, 분개와 결과 확인 순번을 전진시키지 않는다.

| 계산 | 식 또는 규칙 |
| --- | --- |
| 대금 | `체결가 × 체결수량 ÷ U`. 나머지는 항상 0이어야 한다. |
| 최초 지정가 매수 수수료 예약 | `ceil(원대금 × max(maker, taker) ÷ 1,000,000)` |
| 이번 체결 | `N = 체결대금 × 자기 역할의 ppm + 자기 주문의 이전 나머지`. 청구액은 정수 몫, 다음 나머지는 `N % 1,000,000`이다. |
| 잔량 수수료 예약 | 잔량이 있으면 `ceil((잔여 지정가 대금 × 최대 ppm + 나머지) ÷ 1,000,000)`, 종료 시 0이다. |
| 매수 반환 | 기존 예약액에서 실제 대금, 실제 수수료와 다음 예약액을 차감한다. 시장가 매수 잔액은 종료 때 반환한다. |
| 매도 수령 | 대금에서 매도자 수수료를 뺀다. 취소한 수량만큼의 기초자산은 원래 소유자에게 돌려준다. |

[실제 수수료 계산](../domain-fee/src/main/kotlin/com/exchange/core/fee/TradingFeeCalculator.kt#L16-L45)과 [예약 올림](../domain-fee/src/main/kotlin/com/exchange/core/fee/TradingFeeReserveCalculator.kt#L18-L40)의 기준은 그대로 둔다. 동일 주문에서 역할이 바뀌어도 이전 나머지는 그대로 사용한다. 종료할 때 소수 나머지를 새 주문으로 넘기지 않는다.

## 4. 신규 마켓 추가와 공개 조회

### 이미 실행 중인 매칭 그룹에 신규 마켓을 등록하는 경우

현재 [활성화 어댑터](../app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/market/AeronMarketConfigurationActivation.kt#L26-L49)는 준비된 구성의 지문을 보낸다. [거래 세션](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitTradingSession.kt#L17-L26)은 기동 때 받은 목표 구성에서 선행 목록을 만든다. [활성화 처리기](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitOrderHandler.kt#L200-L227)가 이 목록에 없는 후속 구성을 런타임에 구성할 수 있도록 구조 변경 명령에 **실제 추가 정보와 이전 구성 지문**을 넣는다.

1. **등록**. 미사용 자산은 RDB에만 등록할 수 있다. 마켓 등록 시 기초자산과 호가 자산, 담당 그룹, 신규 순번, 양쪽 자릿수, 자원 한도, 최초 P를 고정한다. 자산을 추가해도 잔고가 생기지 않는다. 초기 잔고 또는 입금은 기존 원장 경로를 따른다.
2. **사전 검사**. 계보에 하나의 구조 변경만 허용한다. 모든 담당 그룹이 선행 C와 구성 지문, 실행물과 포맷, 기존 마켓 불변, 자원 여유 및 배치 호환성을 검사한다. 확정 전에는 준비본만 버릴 수 있다.
3. **매칭 준비**. 자금 로그에 변경 계획을 확정해 다른 후보를 막는다. 그 후 각 매칭 그룹은 같은 계획을 로그에 기록하고 맡은 새 마켓에 빈 주문장과 전달 상태를 추가한다. 각 준비 증명에 이전 C와 대상 C, 계획 지문, 담당 계보와 확정 위치를 담는다. 응답이 사라지면 같은 계획을 재개한다.
4. **자금 반영**. 모든 담당의 준비 증명을 확인한 변경 명령만 받는다. 자금 엔진이 C와 새 마켓이 `PREPARING`인 P를 함께 확정한다. 기존 마켓의 예약, 주문 조건, 회원 데이터, 전달·정산 순번과 미확인 전송 의무를 그대로 보존한다. 새 마켓의 진행 위치만 비어 있다.
5. **거래 개시**. 라우팅, 전달, 조회 복구, 공개 자산 단위와 새 스트림 준비가 확인되면 확인된 C와 지문을 포함한 후속 P로 새 마켓만 연다. [최초 준비 검사](../app-order/src/main/kotlin/com/exchange/core/api/order/application/NewMarketAdmission.kt#L17-L22)의 최종 결정은 자금 엔진에도 둔다. 뒤늦게 도착한 예전 준비 응답이 새 마켓을 열 수 없다.

매칭 그룹 일부만 전환되면 동일한 계획을 끝까지 완료한다. 새 마켓의 승인은 자금 엔진이 개시 명령을 적용할 때까지 발행하지 않는다. 호환 기간에는 기존 스트림에 한해 직전과 후속 구성의 라우팅을 함께 인정한다. 소유자와 최초 스트림 버전이 같아야 한다. 구간 전환 전의 미확인 메시지까지 검증할 수 있어야 한다.

[기존 활성화 제약](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/configuration/SplitTradingConfiguration.kt#L164-L201)을 우회하지 않는다. 이미 배치된 그룹과 예약한 한도를 넘는 확장, 새 물리 클러스터 배치, 단일 마켓 전용 모드에서 다중 마켓으로의 전환은 사전에 거절한다. 구조 변경은 일반 정책 변경의 선행 조건이 아니다.

### 조회와 게시

- `PolicyApplied` 사실에 계보, C, P, 공개 규칙과 지문, 적용 위치를 담는다. 거래가 한 건도 없어도 발행한다. 회원 변경은 개인 조회 스트림으로 분리한다. 조회 작업자가 최신 DB 행을 보고 발행 시점을 추정하지 않는다.
- [조회 구성 검증](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/feed/FeedRegistration.kt#L102-L142)은 구조에 사용한다. [주문 원본 비교](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/feed/OrderSourceWriter.kt#L180-L192)에서는 마켓 전체의 수수료 일치 대신 주문별 조건을 대조한다. `order_query`에 조회 범위, 자금 계보, 승인 순번으로 식별하는 접수 조건을 저장한다. 원본과 처리 위치를 같은 트랜잭션에서 반영한다. 같은 키에 다른 본문은 중단한다.
- 과거 수수료는 [확정된 정산 데이터](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/feed/SettlementWriter.kt#L85-L112)로 표시한다. 정산 대기와 수수료 0을 구분한다. Kafka 원장 저장은 기존 거래 ID와 분개 순번을 계속 쓴다. 정책 변경 자체가 잔고나 분개를 만들지 않는다. 정책 게시 성공이 금융 완료를 앞당길 수 없다.
- [기동 시 고정된 카탈로그](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/application/VerifiedMarketCatalogSource.kt#L19-L45)를 검증된 발행본으로 교체한다. [공개한 자산의 단위](../app-api/src/main/resources/db/migration/V23__bind_published_market_asset_scales.sql#L1)는 계속 대조한다. [현재 Redis 게시 검사](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/infrastructure/redis/MarketDataScripts.kt#L25-L46)는 같은 C에서 본문 변경을 제한한다. 공개 정책의 비교 키에 C와 P, 공개 지문을 추가한다. 시세와 차트의 기존 스트림 키에는 P를 넣지 않는다.
- Redis는 같은 계보에서 C와 P가 뒤로 가지 않고 같은 버전의 지문이 일치할 때만 원자적으로 게시한다. 늦은 발행자가 빈 Redis를 복원할 때도 저장한 마지막 공개 위치와 현재 자금 계보를 대조한다. 64비트 버전과 정수 금액을 Lua의 실수로 비교하지 않는다.
- 공개 WAS는 개인 배정, 등급별 요율표와 사용자 ID를 받지 않는다. [서버 공개 모델](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/application/model/PublicMarket.kt#L30-L43)과 [프론트엔드 검증](../frontend/src/market-catalog.ts#L56-L78)에서 새 형식의 호가표를 값으로 읽는다. 구형 문서는 기존 검증기로 읽는다. WebSocket은 거래쌍과 변경 버전만 알려 준다. 알림이 없어도 재연결과 조건 불일치 시 목록을 다시 조회한다.
- 가격 입력과 호가 표시를 구분한다. 예전 5,005원 주문을 신규 호가표에 맞춰 뭉치거나 숨기지 않는다. 정책 게시 지연은 기존 시세 구독과 취소를 막지 않는다. 유효한 정책을 증명할 수 없을 때는 신규 조건을 준비 중으로 표시한다.

## 5. 모듈 책임과 호출 방향

아래 타입과 호출 이름은 제안이다. 외부 시스템 접근은 `app-*`에 둔다. `domain-*`은 전달받은 값과 상태만 사용한다.

| 소유 모듈 | 책임과 대표 호출 |
| --- | --- |
| `domain-market` | `MarketSpec`이 자산 쌍과 체결 단위를, `MarketRules`가 신규 주문 규칙을 보유한다. `rules.selectBand(price)`와 `spec.quoteAmount(price, quantity)`의 검증 범위를 구분한다. |
| `domain-fee` | `TierId`, `FeeSchedule.resolve(tierId)`, 실제 두 요율과 계산 버전을 보존하는 `TradingFeePolicySnapshot`을 담당한다. 회원 배정과 DB 조회는 담당하지 않는다. |
| `domain-order` | 마켓과 수수료 값으로 `OrderTerms`와 예약을 표현한다. `OrderReservationCalculator`가 최초 요구액을 산정한다. |
| `domain-trading` | `TradingPolicyState.apply(change)`와 `resolve(userId, intent)`, 자금 접수 순서, 회원 배정, 승인 원본과 중복 처리를 소유한다. 주문 출처 지문은 여기서 결속한다. |
| `domain-matching` | 전달된 실행 조건과 주문장으로 가격, 수량, 보호 폭, 체결 순서와 종료 사유를 검증한다. 회원 저장소를 참조하지 않는다. |
| `domain-settlement`, `domain-ledger` | 정산은 주문별 조건과 예약으로 청구액과 반환액을 결정한다. 원장은 분개 균형과 중복 방지를 담당한다. 정책표를 다시 읽지 않는다. |
| `app-market`, `app-api` | 관리 유스케이스와 PostgreSQL 저장, 발행 조립, 인증과 HTTP를 담당한다. 서비스 배선은 `app-api`에 둔다. |
| `app-order`, `app-trading-gateway` | 요청과 기대 버전 보존, 운영 명령 전달 포트 구현, 미확인 결과 조회와 재전송을 담당한다. |
| `app-trading-protocol`, `app-trading-engine` | 명령, 원본과 결과의 형식, 역할별 수신, 실행 순서와 ACK를 담당한다. |
| `app-trading-history`, `app-trading-recovery` | 과거 포맷, 체크포인트, 스냅샷, 실행물 지문과 복구 범위를 검증한다. |
| `app-trading-feed`, `app-trading-query`, `app-trading-projection`, `app-market-data` | 확정 사실을 읽어 주문 조회와 공개 목록에 반영한다. `app-ledger-stream`은 원장 전송을 계속 담당한다. |

`app-market`이 필요한 변경 전송 인터페이스는 호출하는 유스케이스 쪽에 둔다. 프로토콜 구현을 직접 참조하지 않는다. `OrderTerms`에는 승인 시 확정한 거래 값만 둔다. 전송 계보, 로그 위치, 관리 명령의 진행 상태는 `domain-trading`이 소유한다. 이렇게 해야 `domain-order`에서 `domain-trading`으로 다시 의존할 필요가 없다.
