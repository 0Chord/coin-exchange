# 거래 정책 전환의 복구 및 검증 기준

[설계 개요](trading-policy-design.md)　[저장 및 실행 계약](trading-policy-contract.md)

구현 전 기준은 `3560d256d02a`다. 아래 내용은 검증 계획이다. 실제로 실행한 조건과 적용 범위는 [실행 검증](trading-policy-evidence.md)에 따로 기록했다. 핵심은 정책 변경, 전송 지연과 재기동이 겹쳐도 동일한 원주문이 같은 조건으로 정산되는지다.

## 1. 가장 먼저 확인할 반례

가격, 수량과 금액은 모두 정수 최소 단위다. 소수 자릿수 0인 가상 마켓을 사용한다. 체결 단위는 1개다. 이 예는 수수료 나머지를 다음 체결로 넘기면서 역할과 정책이 함께 바뀌는 경우다.

| 단계 | 입력과 결과 | 반드시 남을 값 |
| --- | --- | --- |
| 1 | P7의 호가 간격은 1, 최소 주문액은 1이다. 주문장에 1,000에 매도 1개가 있다. A가 1,001에 3개를 매수한다. A의 maker 요율은 300ppm, taker 요율은 500ppm이다. | 원대금 3,003에 수수료 2를 더해 3,005를 예약한다. |
| 2 | A가 taker로 1,000에 1개를 산다. | 수수료 0, 나머지 500,000. 대금 차이 1을 반환한다. 잔량 2개와 예약액 2,004가 남는다. |
| 3 | P8에서 간격을 10, 최소 주문액을 3,000으로 바꾼다. A를 다른 등급으로 재배정한 후 응답을 잃은 1번 요청을 재전송한다. | 새 등급의 maker 요율을 0으로 둔다. 예전 주문은 같은 주문 ID와 P7을 유지한다. 1,001에 새로 내는 주문은 거절한다. |
| 4 | B가 1,000에 4개를 매도한다. B의 taker 요율은 800ppm이다. | A의 2개가 1,001에 체결된다. A에게 `(2,002 × 300 + 500,000) ÷ 1,000,000`의 정수 몫 1을 청구한다. 미사용 예약액 1을 돌려준다. |
| 5 | B는 2개가 남는다. B가 취소하고 같은 토큰으로 재전송한다. | B의 수수료 1, 수령액 2,001. 2개의 잔량은 새 최소액 미만이어도 유지되며 취소 시 2개만 한 번 반환한다. |

A의 최종 지출은 3,003이다. 처음 예약한 3,005에서 두 번에 걸쳐 각 1을 돌려받는다. A의 요율을 새 등급에서 읽거나, 이전 나머지를 잃거나, 새 호가 간격으로 1,001을 검사하면 이 사례가 깨진다. 거래별 양쪽 원장과 수수료 수익 계정까지 대조한다.

정상 실행의 증거를 먼저 저장하고 2~5단계 각각의 전후에서 역할별 강제 종료를 반복한다. 지연된 최초 승인, ACK 유실, DB 단절을 별도로 주입한다. **주문, 원장, 잔고, 순번이 모두 일치**해야 한다. 최종 잔고만 비교하면 중복 분개 뒤 상쇄되는 오류를 놓친다.

## 2. 복구에 반드시 남길 상태

| 위치 | 함께 복원할 데이터 |
| --- | --- |
| 초기 실행 자료 | 계보와 초기 C, 최초 정책과 회원 기준점, 정규 바이트, 실행물과 스키마 지문, 계산 형식, 검증된 초기 잔고. 초기 회원 목록이 비었더라도 그 기준점과 건수를 기록한다. |
| 자금 스냅샷 | 현재 정책 원문과 지문, 마켓별 적용 버전, 회원 배정과 기본 복귀 버전, 등급별 참조 수, 마지막 관리 명령 결과와 진행 중인 조각, 신규 마켓 계획과 증명 |
| 자금의 주문 상태 | 토큰과 최초 입력, 승인 및 거절 영수증, 최초 조건과 예약, 현재 잔량과 나머지, 취소, 승인 후 미전달 입력, 정산 완료 위치와 재전송 확인 상태 |
| 매칭 스냅샷 | 담당 마켓과 소유권, 주문별 최초 승인과 조건, 가격과 FIFO 순서, GTD 시각, 적용 입력 위치, 미확인 결과의 모든 참여자 원본, 새 마켓 준비 상태 |
| 로그와 조회 | 정책 적용 및 회원 변경 명령, 주문과 결과의 실제 처리 순서, 원장 ID와 순번, 각 조회 작업자의 독립적인 확인 위치와 검증 지문 |

**종료한 주문도 영수증이 남아 있으면 원본이 필요하다.** [현재 복원 코드](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/recovery/FundingRestore.kt#L208-L240)는 살아 있는 주문이 없어도 승인된 요청을 다시 검사한다. 반대로 영수증을 수신 확인했어도 주문장에 남은 주문의 원본은 지울 수 없다.

### 복구 절차

1. 복구 대상의 자금 계보, 매칭 담당, 소유권 세대와 실행물, 형식, 초기 지문을 검증한다. 원격 승격은 기존 작성자가 더 이상 쓸 수 없다는 증명이 필요하다.
2. 역할별로 검증된 최근 스냅샷을 고른다. 초기 구성부터의 추가 이력과 정책 자료가 스냅샷에 함께 들어 있어야 한다. 운영 DB의 최신 문서나 최신 서버 설정으로 빠진 부분을 채우지 않는다.
3. 빈 후보 상태에 정책과 회원 기준점부터 복원한다. 행 수, 지문, 적용 번호, 등급별 참조 수와 인덱스를 대조한다. 원주문이 존재하는 모든 보관소에서 조건과 원본의 결속을 검증한다.
4. 원래 예약액과 현재 예약액을 각각 계산한다. 계정별 활성 예약의 합과 실제 보류 잔고, 원장 합계, 주문장 잔량과 만료 순서, 각 스트림의 연속 위치를 비교한다. 아직 전달되지 않은 주문과 정산 대기분은 해당 단계의 상태로 비교한다.
5. 각 역할에서 스냅샷 다음 확정 로그를 원래 순서로 재생한다. 정책 변경이 포함된 묶음은 동일한 처리기를 거친다. 로컬 시계, 현재 회원 DB, Redis와 최신 요율표를 참조하지 않는다.
6. 확인받지 못한 입력과 결과를 같은 출처와 순번으로 재전송한다. 손상된 원본은 적용 전에 차단한다. 재전송 여부와 무관하게 정산 완료 위치는 연속으로 확인한 범위까지만 전진한다.
7. 검증을 통과한 상태만 공개한다. 최신 스냅샷이 잘못됐다면 더 이른 검증본과 빠짐없는 후속 로그를 사용한다. 둘 다 없으면 해당 역할의 거래 준비를 중단한다. 운영자는 누락된 위치와 지문을 볼 수 있어야 한다.

```mermaid
sequenceDiagram
    participant A as 자금 Archive
    participant F as 교체된 자금 리더
    participant M as 매칭 리더
    participant D as 발행 작업자
    A->>F: 스냅샷 P7과 이후 확정 로그
    F->>F: 주문 A 승인, P8 전환, 회원 변경 순서 복원
    F->>M: 미확인 P7 주문 A를 원래 순번으로 재전송
    alt 이미 처리한 입력
        M-->>F: 기존 진행 위치와 미확인 결과
    else 아직 처리하지 않은 입력
        M->>M: A의 원래 조건으로 실행
        M-->>F: 확정된 체결 결과
    end
    F->>F: 원승인 대조와 정산 중복 검사
    F-->>M: 연속 처리한 결과 순번까지 확인
    D->>F: 미확인 명령 결과 재조회
    F-->>D: P8 최초 적용 위치와 결과
    D->>D: 관리 DB에 같은 결정을 기록
```

### 운영 DB와 엔진 기록이 다른 경우

| 관측한 상태 | 처리 |
| --- | --- |
| DB 등록만 끝나고 자금 로그에 명령이 없음 | 엔진은 이전 정책을 쓴다. 직전 확정 번호와 지문이 같은 경우에만 원래 요청을 보낸다. |
| 발행 작업자가 응답을 잃고 자금 엔진에서는 이미 적용함 | 동일 ID로 확정 결과를 조회한다. DB에 한 번만 기록한다. 회원 배정 번호를 다시 올리지 않는다. |
| DB를 과거 백업으로 돌려 DB에서만 과거 적용 이력 일부가 사라짐 | 후속 배포를 막고 자금 로그와 보관한 발행 원문으로 빠진 결정을 순서대로 복원한다. 전체 지문과 회원별 마지막 버전이 맞아야 재개한다. |
| DB에 적용 완료로 기록된 명령이 복구한 자금 로그에 없음 | 별도 발행 대기와 구분한다. 확정 주문도 함께 사라졌을 수 있으므로 거래 개시를 보류하고 누락된 로그와 외부 증명을 찾는다. |
| 동일 순번의 지문이 다르거나 다른 계보에서 복구됨 | 관리 쓰기와 잘못된 발행을 막는다. 신뢰할 실행 이력을 검증할 때까지 해당 범위의 거래 개시를 보류한다. |

DB가 꺼져 있어도 이미 검증한 복구 지점과 확정 로그로 거래할 수 있다. 외부 보호 모드라면 기존에 요구하던 외부 확정 증명까지 필요하다. DB와의 대조가 나중에야 가능할 때는 관리 변경을 먼저 동결한다.

### 로그 보관과 외부 복원

- 자금과 매칭의 물리 로그 위치는 서로 다른 공간의 숫자다. 마켓별 입력과 결과의 원본 ID, 순번, 누적 확인 위치로 연결한다. 매칭이 반영한 모든 승인에는 자금 쪽 최초 기록이 있어야 한다. 자금이 정산한 결과는 복원 가능한 매칭 기록으로 증명돼야 한다.
- 한쪽이 더 앞서도 차이를 원본과 미확인 의무로 설명할 수 있으면 정상이다. 양쪽에서 모두 사라진 미확인 입력, 승인보다 앞선 결과, 없는 원본에 대한 ACK는 복구 중단 사유다.
- [현재 외부 복구 증명](../app-trading-recovery/src/main/kotlin/com/exchange/core/api/trading/infrastructure/recovery/gate/SplitRemoteRecoveryCut.kt#L12-L31)은 마켓 하나와 두 역할을 담는다. 다중 마켓 외부 복구는 자금 한 곳과 각 매칭 계보의 증명, 담당별 마켓과 양방향 연속 위치, C와 정책 적용 이력까지 한 묶음으로 봉인한 뒤에만 허용한다. 그 형식을 검증하기 전에는 단일 마켓의 보장을 확대하지 않는다.
- 구버전 원문은 영구 이력에 남긴다. 메모리에서 전체 옛 정책표를 제거하려면 활성·준비본과 진행 중인 작업이 참조하지 않아야 한다. 활성 주문과 미확인 결과, 영수증이 필요로 하는 실제 값은 각각의 원본에 남긴다.
- 로그를 삭제하려면 검증된 대체 스냅샷, 필요한 구간의 외부 보관 증명과 모든 재생 소비자의 복구 시작 위치를 대조한다. 하나라도 앞선 로그가 필요하면 계속 보관한다. 디스크 한계가 오면 새 변경 또는 접수를 제한한다. 미전송 원본을 시간 기준으로 삭제하지 않는다.

## 3. 현재 코드에서 특히 위험한 부분

아래 가능성은 정상 운영 중 해당 경로를 만날 조건으로 판단했다. 아직 구현하지 않은 기능의 장애 발생률을 측정한 수치는 아니다.

| 위험과 코드 근거 | 발생 조건과 영향 | 방어 기준 |
| --- | --- | --- |
| [기존 구성 비교](../domain-trading/src/main/kotlin/com/exchange/core/trading/request/topology/TradingClusterManifest.kt#L68-L89), [기동 구성 고정](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitTradingSession.kt#L22-L26) | 기존 마켓의 요율만 교체해도 현재 후속 구성 검사에서 거절된다. | C와 P를 분리한다. 신규 마켓만 전체 구성 증명을 교체한다. |
| [하나의 시장 문맥](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingInputValidation.kt#L43-L55), [예약 재계산](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingInputValidation.kt#L91-L114) | 같은 마켓에 다른 등급 두 명만 들어와도 단일 요율 가정이 깨진다. | 마켓의 고정 단위와 승인별 실제 조건을 나눠 검증한다. |
| [지정가](../domain-matching/src/main/kotlin/com/exchange/core/matching/engine/LimitOrderMatcher.kt#L120), [시장가](../domain-matching/src/main/kotlin/com/exchange/core/matching/engine/MarketOrderMatcher.kt#L42), [결과 검사](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingFillValidation.kt#L99), [예약 정산](../domain-order/src/main/kotlin/com/exchange/core/order/settlement/OrderReservationSettlement.kt#L29-L30) | 호가 변경 때 기존 주문이 남아 있으면 정상 체결을 거부할 수 있다. | 최초 지정가와 공통 체결 단위를 구분한다. [지정가 결과](../domain-matching/src/main/kotlin/com/exchange/core/matching/result/LimitOrderResultValidator.kt#L59), [시장가 결과](../domain-matching/src/main/kotlin/com/exchange/core/matching/result/MarketOrderResultValidator.kt#L43-L96)와 [시장가 매도 기준가](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/result/ResultContract.kt#L143-L152)에도 같은 기준을 쓴다. |
| [전달 원본](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/dispatch/FundsDispatchData.kt#L91-L116), [최초 승인 대조](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/state/FundsOriginalValidation.kt#L19-L33), [결과 적용](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsResultApplication.kt#L118-L157) | 정책 교체 직후 지연된 입력이나 한 묶음의 서로 다른 주문에서 발생한다. 잘못 적용하면 오정산이다. | 최초 승인 전체를 주문별로 대조한다. 스트림, 계보와 연속 순번 검사는 유지한다. |
| [압축 주문](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/order/CompactDispatchCodec.kt), [축약 결과](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/result/SparseOrderOrigin.kt#L30-L73) | 첫 주문의 수수료를 다른 참가자에게 대입하면 원본이 바뀐다. | [발행 정책을 고정한 GTC 주문](trading-policy-dispatch-performance.md)은 맨 앞의 연속 주문이 8건 이상이고 정책, 방향, 가격과 수량이 같을 때만 공통 부분을 한 번 보낸다. 각 주문의 지문은 따로 전송하고 복원 후 다시 계산한다. [GTC 체결 결과](trading-policy-wire-performance.md)는 공통 정책과 수수료 조건이 같고 각 원주문의 지문을 다시 검증할 수 있을 때만 축약한다. 조건이 다르면 일반 형식으로 보낸다. |
| [활성 주문 복원](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/recovery/FundingRestore.kt#L98-L128), [주문장 복원](../domain-trading/src/main/kotlin/com/exchange/core/trading/matching/MatchingRecovery.kt#L309), [취소 복원](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/recovery/CancellationRecovery.kt#L75) | 정책 전환 후 첫 재시작에서 과거 주문이 최신 규칙과 달라질 수 있다. | 최초 승인과 보존한 조건으로 검사한다. 현재 상태, 미확인 승인과 취소를 따로 대조한다. |
| [기존 포맷](../app-trading-history/src/main/kotlin/com/exchange/core/api/trading/infrastructure/history/snapshot/TradingManifestCodec.kt#L79-L89), [등급 enum](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/dispatch/OrderReservationMapper.kt#L110-L127), [과거 DB 제약](../app-api/src/main/resources/db/migration/V4__add_order_reservation_fee_snapshot.sql#L19-L29) | 다섯 번째 등급을 등록하면 구형 직렬화나 예약 저장이 실패한다. | 이전 이름과 숫자 코드는 동결한다. 새 형식은 안정된 등급 ID와 실제 요율을 쓴다. |
| [조회 원본 검증](../app-trading-projection/src/main/kotlin/com/exchange/core/api/trading/infrastructure/persistence/feed/OrderSourceWriter.kt#L180-L190), [Redis 게시](../app-market-data/src/main/kotlin/com/exchange/core/api/marketdata/infrastructure/redis/MarketDataScripts.kt#L31-L38), [화면의 고정 원화 표](../frontend/src/market-catalog.ts#L56-L75) | C가 그대로인 정책 변경에서 공개 게시가 거부되거나 화면이 새 표를 읽지 못한다. | C와 P를 함께 대조하고 이전 카탈로그의 역행을 막는다. 두 WAS에서 같은 목록을 확인한다. |

### 기존 코드에서 확인한 재사용 가능 범위

- [기존 접수](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsAdmission.kt#L34-L39)는 토큰 조회를 시장 검사보다 먼저 한다. 거절 영수증과 재시도 가능한 미기록 결과의 구분을 유지한다.
- [수수료 스냅샷](../domain-fee/src/main/kotlin/com/exchange/core/fee/TradingFeePolicySnapshot.kt#L7-L19)은 이미 maker와 taker 요율을 함께 갖는다. [부분 체결 정산](../domain-order/src/main/kotlin/com/exchange/core/order/settlement/OrderReservationSettlement.kt#L86-L139)도 주문별 나머지와 최대 요율을 쓴다. 계산 공식은 재사용하고 최초 조건의 출처를 바꾼다.
- [취소](../domain-trading/src/main/kotlin/com/exchange/core/trading/funding/FundsCancellation.kt#L26-L59)는 원승인을 식별한다. 현재 주문의 권한, 원본과 누적 순번 검사를 그대로 유지한다. 회원 승급을 취소의 선행 조건으로 삼지 않는다.
- [구성 확장](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/MarketActivationState.kt#L18-L70)은 기존 잔고와 진행 위치를 유지하며 새 상태만 만든다. 같은 검사를 정책, 회원 배정과 최초 승인 원본까지 넓힌다.

## 4. 전송 형식과 용량 검사

현재 크기 제한을 다른 계층의 한도로 사용하지 않는다.

| 현재 제약 | 다음 형식에서 확인할 사항 |
| --- | --- |
| [문서의 마켓 수 32개](../app-market/src/main/kotlin/com/exchange/core/api/market/infrastructure/configuration/MarketConfigurationDocument.kt#L22-L24), [설정 원문 65,536바이트](../app-api/src/main/resources/db/migration/V9__create_market_configuration_release.sql#L1-L6) | 기존 등록 문서의 제약이다. 새 발행본은 합의한 항목 수, 전체 바이트와 조각 수로 제한한다. |
| [구성 크기 검사 3,072바이트](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/capacity/ManifestSnapshotSize.kt#L6-L15), [분리 스냅샷의 구성 영역 256KiB](../app-trading-engine/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/cluster/SplitRoleSnapshots.kt#L83-L94) | 서로 다른 검사다. 동적 정책은 별도 길이와 버전이 있는 구역으로 저장한다. 무제한으로 늘리지 않는다. |
| [일반 주문 프레임 32,768바이트와 공유 접수 1,344바이트](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/order/SplitOrderDeliveryCodec.kt#L168-L175) | 관리 명령은 별도 종류로 식별한다. 조각 한도는 경로가 허용한 최솟값에서 헤더와 무결성 정보를 뺀 값이다. 공유 접수에는 회원별 기대값이 사라지지 않아야 한다. |
| [결과 프레임 상한 2MiB에서 32바이트를 뺀 크기](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/result/SplitResultDeliveryCodec.kt#L213-L218), [기본 단일 결과 예산 1MiB](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingIntakeLimits.kt#L14-L16) | 실제 배치 한도, 논리 크기, 직렬화한 프레임을 각각 검사한다. 여러 등급과 정책이 섞인 최악의 비압축 원본으로 검증한다. |
| [자금 스냅샷](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/dispatch/FundsDispatchConfiguration.kt#L112-L140)과 [매칭 스냅샷](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/MatchingIntakeConfiguration.kt#L317) 각각 128MiB | 전체 활성 상태, 수신 중인 변경, 요청 이력, 대기 결과, 조회 보존분, 회원 기본 복귀 이력까지 포함한다. |

- 회원 수, 변경 배치 크기, 마켓별 유효 구간 수, 정책 원문과 조각 크기의 상한은 배포별 자원 계약에 고정한다. 가장 긴 ID, 최대 자릿수, 최대 회원 수와 오래된 주문을 함께 채워 측정한 뒤 값을 정한다. 회원 상태를 임의로 제거해 공간을 만들지 않는다.
- [요청 이력 비용](../domain-trading/src/main/kotlin/com/exchange/core/trading/request/inbox/TradingRequestInbox.kt#L316-L327), [유효 주문 크기 표본](../domain-trading/src/main/kotlin/com/exchange/core/trading/protocol/capacity/OrderSizeProbe.kt#L9-L30), [결과 상한과 descriptor 검증](../app-trading-protocol/src/main/kotlin/com/exchange/core/api/trading/infrastructure/codec/result/ResultFrameSizing.kt#L12-L38)에 새 필드를 반영한다. maker F명과 taker 한 명의 서로 다른 원본, 별도 입력 사본, 효과, 이벤트와 헤더를 모두 센다. 압축 후 크기를 전제로 승인하지 않는다.
- 최대 예약, 취소, GTD 만료, 오류 결과와 해제까지 전달할 수 있는지 확정 전에 검사한다. 이전에 체결 가능했던 정상 주문이 추가 바이트 때문에 조용히 실패하면 전환하지 않는다. 기존 [결과 예산 초과 처리](../domain-trading/src/main/kotlin/com/exchange/core/trading/matching/MatchingSubmission.kt#L42-L54)는 별도 경계 테스트로 유지한다.
- 새 주문 형식과 결과 외부 형식, 각 참여자의 원본 형식을 구별한다. 구 maker와 신 taker가 한 결과에 들어갈 수 있어야 한다. 입력 계약 2에 묶여 있는 취소, IOC, FOK, GTD와 배치 기능은 명시한 호환표와 테스트로 유지한다. 예전 디코더가 알 수 없는 값을 기본 요율로 바꾸면 실패다.

## 5. 전환 순서와 중단 기준

| 단계 | 작업 범위 | 다음 단계로 넘어가는 조건 |
| --- | --- | --- |
| 1. 현재 계약 보존 | 고정 호가, 원화 15개 구간, 한도와 기존 마켓 요율을 초기 관계형 발행본으로 변환한다. | V9 원문, 구성 지문, 기존 공개 자릿수와 일치한다. 주문별 허용 여부와 예약액 차이가 없다. |
| 2. 주문 조건 분리 | 고정 체결 단위와 접수 조건을 분리한다. 최초 승인, 정산, 취소, 복원과 결과 검증에 주문별 조건을 사용한다. | P7과 P8 수치 사례, 동일 토큰, 기존 금액과 복원 테스트가 통과한다. |
| 3. 읽기 호환 | 새 형식 판독기를 자금, 매칭, 전달, 조회와 복구 경로에 먼저 배포한다. 기존 실행물과 구형 판독기를 보존한다. | 혼합 원본, 구버전 입력, 크기 상한, 손상과 단절 사례를 통과한다. 새 형식 쓰기는 아직 닫는다. |
| 4. 일회성 이관 | 검증한 복구 지점에서 초기 정책과 회원 기준점을 봉인하고 기존 활성 주문과 전달 상태를 옮긴다. | 양쪽 역할의 잔고, 주문 ID, 최초 원본, FIFO, 나머지, 요청 이력과 원장 지문이 이관 전과 같다. |
| 5. 정책 적용 | 운영자 권한과 승인, 발송 이력, 회원 변경, 최초 접수와 공개 조회를 연결한다. | 프로세스 교체 없이 정책과 회원 변경이 동작한다. 장애 대조와 공개 지연 테스트가 통과한다. |
| 6. 동적 마켓 등록 | 기존 그룹에서 새 마켓의 준비, 전달과 조회 개시를 분리한다. | 기존 마켓 주문은 끊기지 않는다. 새 마켓은 준비를 증명한 후에만 열린다. |

### 과거 주문 이관

- 누락된 호가 자산의 소수 자릿수는 승인된 기존 설정과 공개 기록으로만 채운다. 서로 다르면 이관을 중지한다. 마켓별로 지정해 둔 단일 요율은 그 시장의 초기 기본 요율로 옮긴다. 마켓 문서의 `feeTier`만 보고 회원 전체에 해당 등급을 부여하지 않는다.
- 기존 주문은 원래 승인, 예약과 당시 구성으로 조건을 복원한다. `LEGACY` 출처와 원문 지문을 남긴다. 실제로 없었던 회원 버전을 만들지 않는다. 구형 요청은 원래 입력 형식과 토큰으로 먼저 비교한다. 미기록 구형 주문은 신규 계약으로 다시 확인한다.
- [실행물 지문](../app-api/src/main/kotlin/com/exchange/core/api/trading/infrastructure/aeron/identity/BoundedExecutionIdentity.kt#L39-L60)과 스키마 검사를 해제하지 않는다. 기존 실행물로 확정 지점까지 복원하고 이전 지문, 각 역할의 확정 위치, 변환 규칙과 새 체크포인트 지문을 함께 봉인한다. 구형 전체 재생도 동일한 전환 지점을 거친다.
- 최초 배포에서 필요한 복구 지점을 안전하게 만들려면 신규 접수 잠시 중단이 필요할 수 있다. 새 형식의 기록을 쓰기 전에는 기존 실행과 원본으로 복귀할 수 있다. 쓴 뒤에는 호환 판독기로 복원하고 값만 새 버전으로 되돌린다. **최초 실행물 교체 후의 정책 변경에는 재배포나 재기동이 없어야 한다.**
- 기존 [기동 시 SQL 조회](../app-market/src/main/kotlin/com/exchange/core/api/market/infrastructure/configuration/MarketSettingsLoader.kt#L21-L40)는 최초 이관과 운영 도구로 한정한다. 새 엔진을 빈 환경에서 처음 열려면 검증한 초기 자료가 있어야 한다. 이미 운영한 엔진의 재기동은 봉인된 초기 자료, 스냅샷과 확정 로그로 수행한다.

## 6. 구현 후 인수 시험

재현 환경은 거래 WAS 두 대, 자금 3노드, 마켓을 맡은 매칭 그룹별 3노드를 기준으로 제안한다. 공개 WAS 두 대는 동일한 Redis를 읽는다. 단일 마켓 전용 외부 복구는 별도 구성에서 먼저 확인한다. 리더 교체를 제외한 정책 적용 시험은 전후의 프로세스 시작 식별자와 클러스터 세대가 같아야 한다.

| 시험 | 장애 또는 입력 | 통과 기준 |
| --- | --- | --- |
| 발행 충돌 | 같은 부모 P의 두 운영 요청, 같은 ID로 다른 본문, 봉인한 표에 구간 추가 | 하나의 변경만 적용한다. 후발 요청이 선행 결과를 덮지 못한다. |
| 등록 무결성 | 호가 경계 바로 아래와 위, 다른 자산 단위, 최소액과 최대액 직전·정확히 일치·직후, 잘못된 ppm, 누락 등급 | 잘못된 발행은 활성 원본을 유지한다. 원화 BTC와 PEPE의 정수 금액은 기존 계산과 일치한다. |
| 회원 | 새 등급 추가, 기본 복귀, 예전 배정 지연, 기본 등급 변경, 배정된 등급 삭제, 회원 배치 중 한 건 충돌 | 명시 배정과 미배정의 차이를 유지한다. 충돌 배치는 일부만 적용하지 않는다. |
| 접수 경계 | 두 WAS가 전환 전후 동시에 주문한다. 승인과 거절 응답을 각각 유실한다. | 최초 결과와 예약 횟수가 동일하다. ACK 이후와 이전 epoch에서 재실행되지 않는다. 무관한 마켓의 견적은 유효하다. |
| 혼합 주문 | 구 maker 여럿과 신 taker, 역할 전환, 일부 체결, 시장가 보호선, IOC, FOK, GTD, 취소 경합 | 가격과 시간 우선, 양측 요율, 잔고, 이월분, 만료 순서, 반환 분개가 기준과 같다. |
| 시장가 매도 지연 | 접수 뒤 한도와 보호 폭을 바꾸고 구 호가표의 최우선 매수 주문과 대조한다. | 접수 한도와 실제 첫 호가로 판정한다. 호가 부재, 금액 초과, 보호 중단 사유가 일치한다. |
| 등급 혼합 배치 | 동일 가격과 수량에 다른 등급, 다른 P, 원본을 서로 바꾼 결과, 단건과 다건 압축 | 정상 배치는 일반 경로와 같다. 손상된 원본은 잔고, 원장과 누적 ACK를 바꾸지 못한다. |
| 변경 전달 | 조각 누락, 순서 변경, 중복, 서로 다른 조각, 준비 중 리더 교체, 확정 직후 응답 유실 | 적용 전에는 기존 값, 확정 뒤에는 새 값만 관측한다. 폐기와 확정이 모두 성공할 수 없다. |
| 저장소 중단 | 정책 PostgreSQL과 Redis를 끈 채 리더 교체와 재기동. DB만 더 새로운 발행본을 가진 상태로 재접속 | 폐쇄된 조회 기능과 거래 엔진을 구별한다. 보존 공간 안에서 기존 거래가 진행된다. 미적용 DB 버전이 승격되지 않는다. |
| 원격 복구 | 마켓별 전달과 정산 ACK 직전·직후 두 역할의 볼륨 유실, 불완전한 증명, 이전 작성자 복귀 | 검증된 보호 범위까지만 복구한다. 최초 승인과 결과가 맞지 않으면 개방하지 않는다. 두 작성자가 동시에 확정할 수 없다. |
| 공개 조회 | 거래 없는 정책 변경, Redis 초기화 후 구 발행자 복귀, 다른 WAS 재접속 | C가 같아도 새 P를 게시한다. 공개 요청 중 시세 JDBC 조회 0회, 개인 요율 노출 0건, 기존 주문장 가격 변형 0건이다. |
| 신규 마켓 | 일부 매칭 그룹만 준비된 채 중단, 조회 검증 실패, 이전 마켓 미전달 승인 유지 | 기존 마켓은 계속 주문을 받는다. 새 마켓은 검증 전 주문 0건이다. 재개 후 새 스트림을 한 번만 연다. |
| 자원 상한 | 최대 크기 원본, 회원 변경과 다중 체결이 겹친 상태에서 스냅샷 저장 | 부족한 자원은 먼저 감지한다. 승인된 주문의 취소와 정산 공간, 응답 복원 공간이 보존된다. |

검증은 동일한 입력 순서와 기록 시각으로 무장애 실행, 초기 자료부터 전체 로그 재생, 스냅샷 이후 재생을 비교한다. 활성 정책과 회원 배정 지문, 보류 잔고, 주문별 조건, 수수료 나머지, 분개 ID와 차변·대변 합계, 시장별 진행 순번을 비교한다. 다른 실행의 물리 로그 오프셋 자체가 같을 필요는 없다.

성능은 동일한 주문 구성과 체결 수에서 변경 전후 접수·정산 p99, 처리량, 승인당 전송량, 변경 1건의 최장 처리 시간, 스냅샷 크기와 복구 시간을 측정한다. 합의된 부하 예산이 없으므로 임의의 처리량을 완료 조건으로 정하지 않는다.

## 7. 이번에 확인한 기존 동작

기준 커밋에서 10개 모듈의 기존 테스트 1,023건을 다시 실행했다. 실패, 오류와 건너뜀은 모두 0건이었다. 자금·매칭을 복원한 뒤 잔액을 한 번만 반환하는 [도메인 사례](../domain-trading/src/test/kotlin/com/exchange/core/trading/KrwOrderLifecycleTest.kt#L127-L158), [PEPE 수수료 나머지 복원](../domain-trading/src/test/kotlin/com/exchange/core/trading/KrwOrderLifecycleTest.kt#L193-L222), [원화 HTTP 통합 사례](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/SplitFundsTradingHttpTest.kt#L2612), [기존 기록 위에 마켓을 추가하는 시험](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/MarketActivationHttpTest.kt#L63-L82)이 포함된다. 현재 시험은 실행 중 정책 교체를 검증하지 않는다.

같은 범위를 다시 실행하려면 저장소에서 아래 명령을 사용한다.

```bash
cd /Users/0chord/Desktop/exchange-core
./gradlew --console=plain --continue \
  :domain-market:test --rerun :domain-fee:test --rerun \
  :domain-order:test --rerun :domain-matching:test --rerun \
  :domain-settlement:test --rerun :domain-trading:test --rerun \
  :app-market:test --rerun \
  :app-trading-history:test --rerun --tests '*TradingManifestCodecTest' --tests '*TradingHistoryCodecTest' \
  :app-trading-protocol:test --rerun --tests '*KrwOrderPolicyCodecTest' \
  :app-api:test --rerun --tests '*DevelopmentFundingSettingsTest' --tests '*PostgresDevelopmentMarketSettingsTest' \
  --tests '*MarketConfigurationHttpTest' --tests '*PostgresMarketConfigurationStoreTest' \
  --tests '*MarketActivationHttpTest' --tests '*SplitFundsTradingHttpTest.KRW*'
```
