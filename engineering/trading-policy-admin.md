# 거래 정책 관리와 주문 접수

운영자는 PostgreSQL에 변경안을 저장하고 다른 운영자가 검토해 승인한다. **주문에 새 조건이 적용되는 시점은 자금 엔진이 변경을 확정한 위치다.** DB에 초안을 쓴 시각, 승인 시각, Redis에 목록이 올라간 시각은 다를 수 있다. 예를 들어 5,005에 접수한 매도는 호가가 5에서 10으로 바뀌어도 5,005에 체결할 수 있다. 이후 들어온 지정가 5,005는 거절한다.

[실행 검증](trading-policy-evidence.md) / [단일 JVM 측정](trading-policy-performance.md) / [설계 배경](trading-policy-design.md)

## 한 번 설정할 항목

정책 관리는 분리형 입력 계약 V2에서 켠다. 최초 도입 시 새 실행물과 스키마, 서명 키를 배치한다. 이 구성에서 값 변경과 기존 매칭 그룹에 마켓 추가는 엔진 재기동 없이 처리한다. 기본 실행은 관리 기능을 켜지 않는다.

| 위치 | 설정과 역할 |
| --- | --- |
| 정책 PostgreSQL | [V24 관계와 제약](../app-api/src/main/resources/db/migration/V24__create_trading_policy.sql)을 적용한다. 별도 DB라면 그 DB에도 정책 스키마가 있어야 한다. `FUNDING_MARKET_DB_URL`, `FUNDING_MARKET_DB_USER`, `FUNDING_MARKET_DB_PASSWORD`로 접속한다. |
| 조회 PostgreSQL | [V25 주문별 정책 출처](../app-api/src/main/resources/db/migration/V25__bind_order_policy_origin.sql)를 적용한다. 조회 작업자가 최초 접수 증거를 저장한다. |
| 자금과 매칭 멤버, WAS가 읽는 동일 노드 설정 | `TRADING_POLICY_PUBLIC_KEY`에 Ed25519 공개 키의 X.509 인코딩을 Base64로 넣는다. 노드 목록과 최초 구성 지문, 자금 계보가 같아야 한다. |
| 관리 WAS | `exchange.policy-admin.enabled=true`. `TRADING_POLICY_PRIVATE_KEY` 또는 `exchange.policy-admin.private-key`에 Ed25519 개인 키의 PKCS#8 인코딩을 Base64로 주입한다. 키와 인증 토큰은 저장소에 두지 않는다. |
| 운영자 | `exchange.policy-admin.operators`에 `이름:토큰의 SHA-256 소문자 64자리:READ+EDIT` 형태의 항목을 쉼표로 구분한다. 작성, 검토, 승인, 발송, 회원 변경 권한은 아래 표를 따른다. 요청은 `Authorization: Bearer <원래 토큰>`을 사용한다. |
| 발송 권한 | 관리 DB 계정과 분리할 때 `exchange.policy-admin.relay-user`와 `exchange.policy-admin.relay-password`를 함께 둔다. `exchange.policy-admin.venue` 기본값은 자금 계보다. |
| 거래 WAS | `exchange.policy-users.tokens`에 `사용자ID:토큰의 SHA-256 소문자 64자리`를 쉼표로 구분한다. 개인 조건을 읽는 WAS는 관리 또는 게시 기능을 켜 둔다. 토큰과 계정 매핑은 서버 설정이다. 회원 등급 배정은 정책 DB에서 바꾼다. |
| 공개 시세 게시 | 거래 WAS에서 `exchange.market-data.redis-publisher=true`, `exchange.market-data.redis-url`, `exchange.order-query.source=archive`, `exchange.order-query.archive-node-configs`, `exchange.order-query.order-book-enabled=true`를 사용한다. 관리 기능 없이 게시만 맡으면 `exchange.policy-publication.enabled=true`를 켠다. 공개 조회 전용 WAS는 Redis에서 읽는다. |

[두 WAS를 시작하는 시험](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/PolicyManagementHttpTest.kt)에는 노드 속성 파일, 접속 주소, 역할별 환경변수와 DB 권한 부여 예가 있다. 최초 구성에 없는 자산 자릿수를 임의로 추정하지 않는다. 거래용 WAS와 접근이 제한된 관리용 WAS를 어떤 네트워크로 구분할지는 배포 환경의 책임이다. 관리 명령에 붙인 서명은 모든 내부 주문 전송의 인증을 대신하지 않는다.

### 최초 등록본과 발행 순번 0

등록 버전과 정책 발행 순번은 독립적이다. 예를 들어 [등록 버전 7로 기동](market-configuration-management.md#최초-기동-구성)하면 관리 WAS는 `market_configuration_release`의 7번을 읽어 실행 구성과 자산 단위, 마켓, 호가표, 한도, 수수료를 대조한 뒤 정책 순번 0으로 저장한다. 이 계정은 등록 테이블을 읽을 수 있어야 한다. 등록본이 없거나 값이 다르면 초기화를 중단한다. 8번이 존재해도 자동으로 선택하지 않는다.

같은 계보로 다시 시작하면 최초 정책의 바이트와 지문을 비교하고 이미 발행한 정책을 유지한다. 고정 호가도 최초 정책과 동일한 등록 버전이 필요하다. 엔진은 주문을 받을 때마다 DB를 조회하지 않는다. 각 주문은 승인 시점의 규칙을 사용하며, 기존 주문과 재전송 결과에 새 정책을 소급하지 않는다.

## 정책을 발행하는 순서

모든 경로는 `/api/admin`에서 시작한다. [컨트롤러](../app-api/src/main/kotlin/com/exchange/core/api/market/api/PolicyAdminController.kt)와 [권한 검사](../app-market/src/main/kotlin/com/exchange/core/api/market/application/PolicyAdminUseCaseImpl.kt)가 이 순서를 처리한다.

| 순서 | HTTP | 권한과 입력 |
| --- | --- | --- |
| 1 | `GET /policy-releases/active` | `READ`. 현재 발행본 전체를 읽는다. 초기 원본 P0에는 아직 개인 조건이 없으므로 첫 발행 전 개인 조건 조회는 503이다. |
| 2 | `PUT /policy-drafts/{id}` | `EDIT`. 초안의 이전 수정 번호와 현재 구성 C, 정책 P, 사유, 수정한 발행본 전체, 회원과 신규 마켓 변경을 보낸다. 새 초안의 `expectedRevision`은 0이다. |
| 3 | `POST /policy-drafts/{id}/validate` | `READ`. 변경 마켓, 최초 허용 가격, 회원 수, 인코딩 바이트 수, 사유와 적용 내용을 검토한다. 응답의 `revision`, `sha256`, `kind`를 보관한다. |
| 4 | `PUT /policy-releases/{version}` | `APPROVE`. 작성자와 다른 계정이 검토한 `draftId`, `revision`, `sha256`을 보낸다. 회원만 바꿀 때는 같은 본문을 `PUT /policy-drafts/{id}/approval`로 보낸다. |
| 5 | `PUT /policy-changes/{changeId}` | `DEPLOY`. 승인 본문에 `expectedConfigurationVersion`, `expectedPolicyVersion`, `kind`를 더한다. 회원 변경이 들어 있으면 `MEMBERS` 권한도 필요하다. 202는 발송 요청을 접수했다는 뜻이다. |
| 6 | `GET /policy-changes/{changeId}` | `READ`. `stage`와 `logPosition`, `changeSeq`, `attempts`, 거절 사유를 읽는다. 응답이 끊기면 같은 ID와 같은 본문으로 5번을 다시 보낼 수 있다. |
| 7 | `PUT /policy-changes/{changeId}/abort` | `DEPLOY`. 미확정 건에 폐기를 요청한다. 확장 잠금 뒤에는 기존 변경을 끝까지 진행한다. 폐기 요청 후에는 최종 결정을 조회한다. |

### 회원 한 명만 변경하는 예

아래는 C1, P2에 `PARTNER` 등급이 이미 있고 사용자의 배정 이력이 없을 때의 예다. 요청 ID와 토큰은 예시이며, 가입이나 인증 토큰 발급은 이 API의 범위에 들어가지 않는다.

```json
{
  "expectedRevision": 0,
  "expectedConfigurationVersion": 1,
  "expectedPolicyVersion": 2,
  "reason": "제휴 계정의 수수료 등급 적용",
  "release": null,
  "members": [{"userId":"alice","expectedRevision":0,"tierId":"PARTNER"}],
  "addedMarkets": []
}
```

검토 결과가 `MEMBERS`이면 회원 전용 승인 경로를 쓴다. 발행 후 정책 번호 P2는 유지되며 alice의 `memberRevision`이 1로 오른다. 기본 등급으로 복귀시킬 때는 `expectedRevision: 1`과 명시적인 `tierId: null`을 보낸다. 한 건의 예상 버전이 어긋나면 배치 전체가 거절된다. 한 번에 최대 1,024건이며, 엔진은 기본 복귀 이력까지 포함해 `min(maxAccounts, 4096)`명의 버전을 보관한다.

### 호가, 한도, 요율을 바꾸는 예

1. 활성 발행본을 복사해 `parentVersion`을 현재 P로, `version`을 더 큰 값으로 둔다. 기존 마켓의 조건만 바꿀 때는 `configurationVersion`과 `configurationHash`를 유지한다.
2. 마켓의 `bands`에 `fromInclusive`와 `tick`을 오름차순으로 쓴다. `limits`에는 주문 유형과 방향별로 `minimumAmount`, `maximumAmount`, `allowed`를 지정한다. 호가 보호 폭은 `marketOrderProtectionBps`다. 시장가 주문의 허용 조건은 IOC다.
3. 수량 간격, 호가와 금액은 최소 단위의 양의 정수 **문자열**로 쓴다. 한도를 두지 않으면 두 금액을 모두 `null`로 쓴다. `rates`의 maker와 taker 요율은 백만분율 정수다. 요율을 바꿀 때는 새 `scheduleVersion`을 쓰고 모든 등급의 값을 넣는다.
4. 수정한 발행본을 초안의 `release`에 넣는다. 회원을 같이 변경하면 `POLICY_WITH_MEMBERS`, 정책만 바꾸면 `POLICY`다. 조건이 달라진 마켓에만 새 `marketRevision`을 부여한다.

`entryStep`은 신규 주문 수량 간격이다. 체결 단위인 `executionStep`의 양의 배수여야 한다. 기존 자산의 원장 자릿수, 마켓의 자산 쌍, 체결 단위, 매칭 그룹은 기존 ID를 유지하면서 바꿀 수 없다. 새 호가표는 최대 32구간이다. 입력 JSON 상한은 1MiB이고 정규화된 명령 상한은 256KiB다. 가격과 수량의 조합이 유효한지 제한된 연산으로 판정할 수 없으면 `ORDER_VALIDATION_BUDGET_EXCEEDED`로 돌려보낸다.

### 신규 마켓

`ADD_MARKETS`는 C를 1 올리고 기존 배치 뒤에 마켓을 붙인다. 자산, `PREPARING` 마켓과 `addedMarkets`의 담당 계보, 순서, 소유 세대를 같이 승인한다. 가동 중인 매칭 그룹이 준비됐다는 기록을 모은 뒤 자금 배치를 바꾼다. 이때 새 주문은 `503 MARKET_PREPARING`이고 기존 마켓은 계속 거래할 수 있다.

Redis 목록과 주문장, 조회 진행 위치, 양쪽 클러스터의 구성을 대조한 뒤 별도 정책 발행으로 `OPEN`한다. 거래를 막고 취소만 허용할 때는 `CANCEL_ONLY`를 쓴다. `RETIRED` 전환은 잔여 의무를 검사하고, 같은 ID로 되살릴 수 없다. 단일 마켓 전용 외부 복구 설정에서는 마켓 확장을 차단한다.

## 발송 응답과 실제 적용을 구분하는 방법

```mermaid
sequenceDiagram
    actor Operator as 운영자
    participant API as 관리 WAS
    participant DB as 정책 PostgreSQL
    participant Funds as 자금 엔진
    participant Match as 매칭 엔진
    participant Redis as 공개 시세
    Operator->>API: 승인된 변경을 같은 changeId로 요청
    API->>DB: 변경 요청과 발송할 바이트를 함께 저장
    API-->>Operator: 202 REGISTERED
    API->>DB: 30초 발송권 획득
    API->>Funds: 서명된 조각과 SEAL
    opt 신규 마켓
        API->>Match: 매칭 그룹의 준비 확인
        API->>Funds: 배치 잠금 및 준비 증거
    end
    API->>Funds: COMMIT
    Funds->>Funds: 자금 로그에서 변경과 주문 순서 확정
    alt 응답 유실 또는 DB 기록 실패
        API->>Funds: 같은 순번과 지문으로 다시 요청
        Funds-->>API: 기존 결정 반환
    else 정상 응답
        Funds-->>API: 결정과 로그 위치
    end
    API->>DB: 결정 기록 및 적용 버전 갱신
    opt 공개 목록이 변함
        API->>Redis: 확정된 목록 게시
        API->>DB: 게시 위치 기록
    end
    Operator->>API: 변경 상태 조회
    API-->>Operator: 적용 결과와 게시 진행 위치
```

- `REGISTERED`, `PREPARING`, `UNCONFIRMED` 동안 같은 자금 계보의 다음 변경은 기다린다. 발송자는 DB에서 `FOR UPDATE SKIP LOCKED`로 한 건의 발송권을 얻는다. 중간에 종료되면 기한이 지난 뒤 다른 발송자가 인계할 수 있다.
- `SEAL`은 누락된 조각과 내용 검사를 끝낸 단계다. `COMMIT` 전까지 기존 규칙을 쓴다. `ABORTED`, `REJECTED`이면 새 규칙은 적용되지 않는다. `UNCONFIRMED`에서는 이미 적용됐을 수 있으므로 새 ID로 반대 변경을 먼저 등록하지 않는다.
- `APPLIED`이면 자금 엔진이 확정한 위치에서부터 새 규칙이 적용됐다. 공개 목록 게시가 뒤처질 때는 `publicSeq`와 `changeSeq`를 비교한다. `PUBLISHED`는 게시 위치가 도달했거나, 공개 목록을 건드리지 않는 회원 전용 변경이 확정됐다는 뜻이다. 모든 사용자 브라우저가 새 값을 받았다는 뜻은 아니다.
- 새 규칙을 되돌리려면 이전 내용을 복사해 더 높은 버전으로 다시 승인한다. 승인본이나 확정 로그를 덮어쓰지 않는다.

## 주문자에게 보이는 변화

1. `GET /api/trading/v3/markets`에서 공개 시장과 구성 버전을 읽는다. `GET /api/trading/v3/me/markets/{marketId}/terms`는 인증한 계정 자신의 조건을 반환한다. 개인정보와 회원 등급을 공개 목록에 배포하지 않는다.
2. 새 주문은 `POST /api/trading/v3/markets/{marketId}/orders`로 기존 채널과 요청 순번에 `expectedConfigurationVersion`, `expectedMarketRevision`, `expectedMemberRevision`을 붙여 전송한다. 사용자의 인증 정보와 요청 소유자가 일치해야 한다.
3. 제출 전에 적용 조건이 달라졌으면 `409 POLICY_CHANGED`에서 멈춘다. 자금 예약은 일어나지 않는다. 조건을 다시 표시하고 사용자 동의 후 제출한다. 반면 이미 접수된 주문의 응답을 잃었을 때는 원래 토큰과 본문을 그대로 보내 첫 주문의 결과를 찾는다.
4. 체결 시 매도와 매수 각각의 원주문에 고정된 요율을 쓴다. 주문이 처음 들어올 때와 주문장에 남았다가 체결될 때 역할이 달라질 수 있어 두 요율을 보관한다. 잔량 취소는 원래 예약의 남은 금액과 수량을 사용한다.

정책 DB를 읽을 수 없으면 관리 요청과 최신 개인 조건 조회에 실패할 수 있다. 이미 확정한 주문의 체결, 취소, 정산과 복원에는 새 정책 조회가 필요 없다. 이 구분이 깨지면 주문 경로에서 정책 DB 장애를 그대로 받게 된다.
