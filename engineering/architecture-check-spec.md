# #19 마무리 상세 명세 — 현재 기준·흐름·완료 근거

> Phase 6에서 주문 예약과 원장 저장 포트를 `app-api`의 각 `application/port`로 옮겼다. 아래 이행 기록의 과거 위치와 현재 위치가 다르다. 현재 코드에 적용하는 경로는 [폴더별 책임](conventions-design.md)과 [ProjectLayoutPolicy](../architecture-tests/src/test/kotlin/com/exchange/architecture/policy/ProjectLayoutPolicy.kt)를 따른다.

> **#25 최종 확인 — 2026-10-03:** 현재 운영 검사는 P01~P09다. 같은 통합 커밋의 CI·HTML/XML, 실패 이유와 고칠 위치는 [#25 결과 읽기](ci-result-reading-review.md), 수용 조건은 [최종 명세](ci-result-reading-spec.md)에 연결한다. 아래 #19와 후속 구현 기록의 숫자·미실행 표시는 각 작성 시점의 이력이다. 구조 통과를 DB·시간 초과·복구 보장으로 확대하지 않는다.

> **#23 구현 연결 — 2026-10-02:** #36 병합 통합 커밋 `59dfe6c`에서 내부 타입·잔량 직접 대입을 제한하고 내부 공유 참조를 유지했다. P09 매칭 접근 검사를 추가하고 콜백·실패·3초·interrupt·close를 실제 실행 테스트로 보강했다. [상세 명세](state-access-boundaries-spec.md), [구현 읽기](state-access-boundaries-review.md), [실행 기록](state-access-boundaries-verification.json)에 현재 진행·완료 결과를 연결한다. 아래 이전 병합 기록은 보존한다.

> **#21 구현 업데이트 — 2026-10-02:** 저장 포트·기술 구현 12개 파일을 이동하고 설정별 Bean 연결과 기존 SQL·트랜잭션을 유지했다. P08에 기존 17개 이름 규칙·최종 폴더 정책을 연결하고 네 이행 폴더를 종료했다. 제품·DB 81개와 구조 353개를 재실행해 실패·오류·skip 없이 통과했고 필수 P01~P08을 확인했다. 로컬 구현 결과이며 PR·원격 CI·병합은 별도다. [명세](storage-boundaries-spec.md)와 [구현 기록](storage-boundaries-review.md)을 현재 근거로 읽는다. 아래 #19/#20의 이전 실행 기록은 보존한다.

> **현재 운영 적용 업데이트 — #20, 2026-10-02:** 주문 제출·취소 UseCase, MatchingCoordinator, OrderController와 내부 Service의 이름·폴더·Bean 연결을 이행했다. 아래 #19 마무리 시점의 커밋·다섯 검사·PR/실행 기록은 역사로 보존한다. 현재 #20 명세는 [상세 설계](order-usecases-spec.md), 실제 흐름·파일·실행 결과는 [구현 기록](order-usecases-review.md)에 둔다.

| 현재 검사 | 실제 적용 | 남은 범위 |
| --- | --- | --- |
| P01~P05 | ARCH-01·02·06·08과 Bean 조립, 기존 적용 유지 | 각 검사에 명시한 직접 참조·계약의 한계 유지 |
| P06 | 전체 실제 HTTP·변환 코드의 ARCH-03 | HTTP 요청·JSON·금액은 별도 API/DB 테스트 |
| P07 | 전체 실제 application의 ARCH-04. 일반 보조 코드도 포함 | config는 구현 조립 허용. 실제 Spring 조립·프록시는 통합 테스트 |
| P08 | 저장·발행·Repository·Entity를 포함한 이름 17개 규칙과 전체 main 원본의 정확한 폴더·package | 네 이행 폴더 종료. 일반 이름의 업무 의미와 동적 실행은 리뷰·제품 테스트 |
| P09 | app-api 전체에서 매칭 엔진·내부 주문 직접 참조 금지, 정확한 config의 Configuration에서만 processor 구현 허용 | 직접 참조 범위이며 runtime·Java/reflection 차단이 아님. DB·불변 계약은 #22 |
| 보고서 확인 | P01~P09 각각 한 번 실행·성공. 누락·중복·skip·실패 거절 | 원격 PR·CI·병합은 이번 로컬 구현과 별도 |


상태: **문서 마무리 로컬 구현·대조 완료**. 2026-10-01. 공통 컨벤션·개발/주문 흐름을 저장소 파일로 정리하고 README를 연결했다. 제품·검사 코드와 테스트는 변경하지 않았다. 마무리 PR·CI·병합과 원격 #19 완료 기록은 다음 단계다.

대상: [#19 공통 구조 검사 기반 구현 및 명세 v1 적용](https://github.com/0Chord/coin-exchange/issues/19). 상위 [#18](https://github.com/0Chord/coin-exchange/issues/18)의 범위와 기존 우선순위를 유지한다.

## 먼저 읽을 마무리 범위

**결과:** 다른 개발자나 다음 AI 세션이 저장소만 보고 어떤 검사가 실행되는지, 무엇은 아직 검사하지 않는지, 주문 처리의 실패 경계는 어디인지 알 수 있게 한다.

이번 로컬 구현은 세 묶음을 완료했다.

1. 공통 컨벤션을 최신 합의에 맞춰 저장소 문서로 정리한다.
2. 제출·정산·취소의 정상·거절·실패 흐름을 실제 코드와 연결한다.
3. 검사별 적용 상태·실행 근거·후속 책임을 기록하고 #19 완료 조건과 대조한다.

새 구조 검사, 전면 이름·폴더 이동, 새로운 검증 도구 도입은 추가하지 않는다. ARCH-07의 상태 접근 심화 검증은 #22~23에서 다룬다. 모든 후속 티켓을 끝내야 #19를 닫을 수 있는 구조로 만들지 않는다.

**배치표 질문:** 직접 선택 답변은 없었다. 사용자가 문서 마무리 범위를 확인하고 구현을 요청한 뒤, 이번 작업은 그 범위로 진행했다. 전체 클래스 재조사를 추가 완료 조건으로 만들지 않았으며 당시 배치표는 #20~21의 이동 참고자료로 남긴다. 이 진행 가정은 아래 문답과 구분해 기록한다.

## 확인한 기준점과 현재 적용 상태

- 최신 통합 기준: `feature/phase-2/integration`의 `4e3fa45d1d9289bb15a04a9edadbac87f283094e`.
- [PR #32](https://github.com/0Chord/coin-exchange/pull/32)는 2026-10-01 병합됐다. #19는 같은 날 확인 시 **OPEN**이며 완료 체크는 남아 있다.
- 병합 커밋과 리뷰 대상 `9ce29e862546f72ec5f5963ad18302d70b03dec1` 사이의 파일 내용 차이는 없다. 실행 근거는 해당 리뷰·검증 시점으로 표시하며, 이번 문서 수정에서 테스트를 다시 실행했다고 쓰지 않는다.
- 현재 운영 적용은 [ProductionArchitectureTest](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/architecture-tests/src/test/kotlin/com/exchange/architecture/ProductionArchitectureTest.kt)의 다섯 검사에서 확인했다.

| 검사 | 현재 상태 | #19의 완료 근거 | 다음 책임 |
| --- | --- | --- | --- |
| 모듈 등록·운영 출력 수집 | 운영에 적용 | 발견한 모듈과 전달 목록 대조, 누락·손상·빈 입력을 성공으로 처리하지 않는 회귀 사례 | 새 모듈의 등록은 이후 변경에서 유지 |
| ARCH-01 순수 도메인의 기술 독립 | 운영에 적용 | 순수 규칙·포트·실행기 역할을 구분한 예제와 운영 검사 | 실제 상태·외부 호출의 의미는 #22~23 |
| ARCH-02 직접 모듈 의존 방향 | 운영에 적용 | 코드의 직접 타입 참조와 Gradle의 직접 선언을 각각 검사 | 전이·동적 의존 전체 감사는 제외 |
| ARCH-03 HTTP 진입 경계 | 예제 검증 완료, 운영 미적용 | 정상·우회·역할 충돌·누락 예제 | #20에서 실제 컨트롤러 연결·활성화 |
| ARCH-04 애플리케이션 구현 독립 | 예제 검증 완료, 운영 미적용 | 업무의 구현 의존 금지와 config 조립 허용 사례 | #20~21에서 실제 역할·구현 경계 연결·활성화 |
| ARCH-05 이름·package·원본 폴더 | 예제 검증 완료, 운영 미적용 | 개별 이름 규칙과 별도 파일 검사, 신규 파일·누락·손상 회귀 | #20~21에서 이동과 활성화 |
| ARCH-05 업무 자동 등록 금지·Bean 선언 | 운영에 적용 | 업무 객체의 `@Service`·`@Component` 계열 금지, 허용 config의 `@Bean` 선언 검사 | 실제 Spring 주입·프록시는 #20~21에서 검증 |
| ARCH-06 공개 포트 계약 | 운영에 적용 | 기술 타입 누출·공개 메서드·상속·제네릭 회귀, 실제 포트 계약 검사 | 실제 저장·SQL·트랜잭션은 #21~22 |
| ARCH-07 상태 접근·실행 경계 | 후속 범위 | 이번 완료 조건에 검사 구현을 추가하지 않음 | 불변 상태·DB #22, 가변 주문장·실행기 #23 |
| ARCH-08 테스트·벤치마크 역의존 | 운영에 적용 | 비운영 출력 및 합의한 외부 테스트 도구의 직접 참조·선언 검사 | 모든 라이브러리의 의미·테스트 품질 판단은 제외 |

‘예제 검증 완료’는 **만든 검사기가 그 예제를 구분한다**는 뜻이다. 현재 운영 코드 전체가 새 계층·이름·폴더 기준을 지킨다는 뜻이 아니다. 운영 미적용은 후속 책임을 가진 이행 상태로 기록하고, 패키지 전체를 검사에서 빼는 예외로 바꾸지 않는다.

## 문서의 책임과 저장 위치

다음 파일을 로컬 저장소에 정리했다. 기존 원격 파일과 이번에 추가한 파일을 구분하며, 로컬 작성은 원격 반영·병합과 다르다.

| 저장소 경로 | 현재 자료 | 마무리 작업 |
| --- | --- | --- |
| `engineering/architecture-check-spec.md` | 기존 원격 파일에 이번 마무리 절을 보완 | 이 절을 완료 근거와 인계의 기준으로 유지. 과거 ARCH-05·각 검사 명세는 그대로 보존 |
| [engineering/conventions-design.md](conventions-design.md) | 이번 로컬 구현에서 추가 | 최신 책임·명명·정확한 목표 폴더·Bean 조립·상태 분류·주석 기준을 반영 |
| [engineering/flow-and-scope-contract.md](flow-and-scope-contract.md) | 이번 로컬 구현에서 추가 | 개발 단계·실제 주문 정상/실패 흐름·트랜잭션·timeout·기존 테스트와 한계를 코드에 연결 |
| `engineering/architecture-*-review.md` 및 `*-verification.json` | 저장소에 추적됨 | 기존 실행 시점·명령·소스 기준·미실행 범위를 보존하고 연결. 옛 실행 숫자를 새 실행으로 재작성하지 않음 |
| [README.md](../README.md) | 기존 원격 파일을 로컬에서 보완 | 개발 기준·흐름·적용표와 Docker 없는 구조 검사 명령·보고서 위치를 연결 |
| 기존 전체 역할·배치표 | 데스크톱의 당시 조사 자료를 보존 | #20~21 이동 참고로 남김. 이번에 전수 재조사하거나 이름 등록표로 복원하지 않음 |

각 문서에 같은 명세를 복제하지 않는다. 공통 컨벤션은 ‘따를 기준’, 흐름 문서는 ‘현재 코드의 처리·실패 경계’, 이 명세는 ‘#19를 끝낼 근거와 후속 책임’을 맡는다. HTML은 이 파일들을 읽는 화면이며 저장소 문서를 대체하는 유일한 근거로 사용하지 않는다.

### 공통 컨벤션에서 정정할 내용

- `app-api`의 API·application·infrastructure·config와 순수 Kotlin 코어의 구분을 유지한다. 허용 폴더 정책은 기존 `ProjectLayoutPolicy`를 참조한다.
- 외부 진입점은 `UseCase`, 내부 협력자는 책임에 맞는 `Service`·`Coordinator`·`Calculator`·`Resolver`·`Store` 등의 이름을 쓴다. `Service`라는 이름과 Spring `@Service` 자동 등록은 서로 다른 기준이다.
- 업무 객체의 DI 조립은 config의 `@Bean`으로 한다. 기존 HTTP Controller·Advice 자동 등록 허용을 유지한다.
- 일반 `OrderManager`처럼 개별 이름 규칙의 선택 대상이 아닌 클래스는 이름만으로 거절하지 않는다. 파일 위치는 검사하고, 역할·업무 책임·정확한 이름은 사람이 리뷰한다. 모든 타입을 분류해 하나의 접미사로 강제하지 않는다.
- 도메인 포트 선언과 실제 외부 호출, 불변 객체의 검증 후 새 객체 반환과 가변 주문장 상태 소유를 구분한다.
- 의도한 PostgreSQL 조건부 `UPDATE … RETURNING`을 유지한다. 이를 구조 위반이나 무조건 도메인 메서드로 대체할 대상으로 쓰지 않는다.
- 주석은 이유·불변식·동시성·실패 계약을 남긴다. 한국어 KDoc이 도움이 되는 계약에만 사용하며, 주석 수를 줄이는 것을 완료 기준으로 삼지 않는다. 코드 주석 일괄 정리는 #24다.

## 입력 → 판단 → 마무리 결과

1. **입력:** 병합된 통합 코드, #19 본문, 기존 합의, 검사별 명세·실행 기록, 로컬 컨벤션·흐름 초안.
2. **현재 기준 선택:** 최신 합의와 코드에서 적용 상태를 확인한다. 옛 자동 역할 분류처럼 폐기한 설명은 역사로 표시한다.
3. **문서 정리:** 규칙마다 대상·허용/금지·현재 활성화·검증 근거·한계·후속 티켓을 연결한다. 실제 주문의 정상·거절·실패 경로는 코드 심볼에 연결한다.
4. **대조:** 누락된 근거, 다른 커밋의 결과, 코드와 다른 설명, 로컬 전용 링크를 찾는다. 결과가 없으면 ‘미검증’으로 남긴다.
5. **준비 결과:** 문서가 일치하면 마무리 PR을 작성할 준비가 된다. 이번 상세 설계만으로 이슈를 닫거나 체크를 완료하지 않는다.
6. **구현 이후 종료:** 문서 PR의 리뷰·CI·병합을 확인하고 #19에 최종 문서·적용표·실행/미실행·후속 책임을 연결한다. 필수 항목을 충족한 뒤에만 완료 처리한다. 원격 게시·종료는 해당 요청이 있을 때 진행한다.

문서에서 새로운 코드 결함이나 보장 차이가 발견되면 다음처럼 처리한다. 단순 설명 오류는 문서를 고친다. 실제 검사 결함으로 #19의 완료 근거가 성립하지 않으면 재현 사례와 영향 범위를 드러내고 이슈 안에서 수정 범위를 정한다. 기존 주문/저장 흐름의 별도 결함은 담당 #20~23에 넘기며, 현재 없는 전체 롤백·자동 복구를 몰래 추가하지 않는다.

## 주문 흐름 문서가 담아야 할 경계

아래는 **현재 코드에서 확인한 문서화 대상**이다. 이번 설계에서 DB·Spring·주문을 실행해 새로 검증한 결과가 아니다.

| 흐름 | 문서에 적을 순서·분기 | 반드시 구분할 보장 | 실제 코드 근거 |
| --- | --- | --- | --- |
| 제출·정산 | 입력/지원 조건 확인 → 같은 마켓 실행기의 사전 예약 → 매칭 엔진 → 이벤트 발행 → 체결별 정산 → 응답 | 예약·이벤트·각 체결의 트랜잭션은 별도. 여러 체결 전체를 하나의 롤백 단위로 쓰지 않음 | [OrderSubmissionService.submit](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/order/OrderSubmissionService.kt), [OrderFundingService.reserve](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/order/OrderFundingService.kt), [TradeSettlementService.settle](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/order/TradeSettlementService.kt) |
| 취소·해제 | 엔진에서 존재·소유자 판단 → 성공한 주문만 제거 → 이벤트 발행 성공 → 예약 해제 → 응답 | 거절이면 해제 미호출. 해제의 중복 반환 방지와 HTTP 재시도의 동일 응답은 다름 | [OrderCancellationService.cancel](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/order/OrderCancellationService.kt), [OrderReservationReleaseService.release](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/order/OrderReservationReleaseService.kt) |
| 부분 실패 | 예약 실패 / 엔진 실패 / 발행 실패 / 뒤쪽 체결 정산 실패 / 해제 실패를 각각 표시 | 먼저 커밋한 DB 상태와 메모리 변경이 남을 수 있음. 현재 없는 보상·재시작 복구를 주장하지 않음 | [MarketWorker.submit](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/domain-matching/src/main/kotlin/com/exchange/core/matching/MarketCommandProcessor.kt) 및 위 서비스·발행 구현 |
| 대기 시간 초과 | API가 Future를 최대 3초 기다린 뒤 실패할 수 있음 | 대기 종료는 worker 취소·DB 롤백이 아님 | [MatchingApplicationService.process](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/matching/MatchingApplicationService.kt) |
| 저장 구현 | 조건부 갱신과 변경 후 잔고 반환, 예약 잠금·갱신 | `RETURNING` 사용 의도를 보존. 어노테이션 존재만으로 실제 프록시·트랜잭션 성공을 증명하지 않음 | [PostgresBalanceStore](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/ledger/persistence/PostgresBalanceStore.kt), [PostgresOrderReservationStore](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/app-api/src/main/kotlin/com/exchange/core/api/order/persistence/PostgresOrderReservationStore.kt) |

흐름 문서에서는 각 심볼에 저장소 상대 링크 또는 기준 커밋 링크를 연결하고, 존재하는 관련 테스트와 그 테스트의 실행 시점을 별도로 적는다. 전체 정상·실패 경로가 현재 테스트로 모두 검증됐다고 일반화하지 않는다.

## 정상·불일치·누락 수용 사례

마무리는 문서·근거 대조 작업이므로 설명을 그대로 반복하는 자동 테스트를 신설하지 않는다. 아래 사례를 문서 리뷰와 링크·자료 확인에 사용한다.

| 입력·상태 | 기대 판단 | 근거 |
| --- | --- | --- |
| 적용표에 ARCH-01/02/06/08과 Bean 조립을 운영 적용, 나머지 이름·계층을 후속 활성화로 기록 | 통과 | 실제 `ProductionArchitectureTest`의 호출과 일치 |
| 모든 ARCH 검사가 현재 운영 코드에 적용됐다고 기록 | 정정 전 완료 불가 | 예제 통과와 운영 활성화의 차이를 숨김 |
| 허용된 application 폴더의 일반 `OrderManager`를 ‘분류 실패로 거절’한다고 기록 | 현재 기준으로 정정 | 폐기한 전체 역할 분류를 되살림. 업무 역할은 의미 리뷰 |
| 업무 `@Service` 자동 등록 허용, 또는 `RestController`까지 금지라고 기록 | 현재 기준으로 정정 | 명시적 Bean 조립과 HTTP 예외 합의에 어긋남 |
| 순서 설명에서 이벤트 발행 전에 예약 해제를 실행하거나, timeout이면 전체 롤백이라고 기록 | 코드와 대조해 정정 | 현재 호출 순서·실패 경계와 다름 |
| JSON에는 당시 제품 테스트가 `UP-TO-DATE`인데 최신 코드에서 전부 재실행했다고 기록 | 실행 근거를 분리 | 기록 파일 존재·기존 결과와 이번 실제 실행은 다름 |
| 주요 문서 링크가 개인 절대 경로 또는 로컬 서버만 가리킴 | 저장소 링크로 바꾸기 전 완료 불가 | 다른 개발자·세션이 저장소에서 재현할 수 없음 |
| 실제 검사 입력이 누락·손상됐는데 위반 0개만 적고 통과 처리 | 완료 불가, 준비 오류·미평가 기록 | 검사를 실행하지 못한 것을 정상 결과로 인정할 수 없음 |
| 운영 미적용 검사에 활성화 티켓 또는 범위 이유가 없음 | 인계 누락으로 보완 | #19 완료 뒤 누가 무엇을 검증할지 알 수 없음 |
| ARCH-07 구현이 아직 없지만 #22~23 책임과 구조 검사 한계를 명시 | #19 종료를 막지 않음 | 기존에 분리한 실제 상태·실행 검증 범위 |

## 검증 근거와 실행 방법

### 이미 확인한 결과

- [PR #26](https://github.com/0Chord/coin-exchange/pull/26) → 수집·ARCH-01, [#27](https://github.com/0Chord/coin-exchange/pull/27) → ARCH-02, [#28](https://github.com/0Chord/coin-exchange/pull/28) → ARCH-06, [#29](https://github.com/0Chord/coin-exchange/pull/29) → ARCH-08, [#30](https://github.com/0Chord/coin-exchange/pull/30) → ARCH-03, [#31](https://github.com/0Chord/coin-exchange/pull/31) → ARCH-04, [#32](https://github.com/0Chord/coin-exchange/pull/32) → ARCH-05를 최신 통합 브랜치의 병합 이력에서 확인했다.
- [PR #32 독립 리뷰](https://github.com/0Chord/coin-exchange/pull/32#pullrequestreview-5376774108)는 `9ce29e8`에서 구조 테스트 **317개 실행, 실패·오류·건너뜀 0**을 기록했다. 실제 Bean 검사 대상은 113개 타입이었다. 별도 컨텍스트 리뷰에 P0~P3 결함은 보고되지 않았다.
- 기존 [ARCH-05 검증 기록](architecture-05-verification.json)의 전체 build는 성공했지만 당시 제품 테스트 243개는 `UP-TO-DATE`였다. 이를 이 문서 작성 시점의 제품 테스트 재실행 근거로 바꾸지 않는다.
- 같은 PR의 [CI 실행](https://github.com/0Chord/coin-exchange/actions/runs/36832289650/job/110271433703)과 [보고서 업로드 단계](https://github.com/0Chord/coin-exchange/blob/4e3fa45d1d9289bb15a04a9edadbac87f283094e/.github/workflows/build-and-test.yml)를 확인했다. 현재 CI는 전체 build의 테스트를 재실행하고 `test-reports`를 올린다. 보관 기간은 7일이므로 링크만을 영구 근거로 삼지 않는다.

### 마무리 구현 때 확인할 것

1. 현재 기준점에서 문서의 심볼·링크·적용표를 실제 코드와 대조한다. 다른 코드에 대한 오래된 실행 결과면 기준 커밋을 표시하거나 필요한 검사만 다시 실행한다.
2. 독립 구조 검사 명령은 `./gradlew :architecture-tests:test --no-daemon --console=plain`이다. 새 실행을 완료 근거로 기록해야 할 때는 `--rerun-tasks`로 실제 실행 여부를 확인한다. 서버·DB·Docker를 시작하는 검사 경로가 아니다.
3. 결과는 `architecture-tests/build/reports/tests/test/index.html`과 `architecture-tests/build/test-results/test/TEST-*.xml`에서 읽는다. 전체 검증은 기존 `./gradlew build --no-daemon --continue --stacktrace --rerun-tasks`이며 DB 통합 테스트 때문에 Docker가 필요하다. 두 명령의 보장을 구분한다.
4. 문서만 바뀌고 코드·빌드가 그대로면 불필요한 새 테스트를 쓰지 않는다. 기존 결과는 실행 시점·커밋과 함께 보존하고, 마무리 PR의 실제 CI 결과는 별도로 기록한다. 전체 주문 시나리오의 최신 로컬 실행을 이번 설계에서 이미 끝낸 것으로 표시하지 않는다.

이번 마무리의 검증은 원격 병합 상태, 실제 코드·정책·테스트 소스, 문서·링크·HTML의 일치 대조다. **새 Gradle 테스트 실행은 하지 않았다.** 변경이 문서에 한정돼 기존 테스트를 다시 실행하거나 새 테스트를 작성하지 않았다. 기존 317개 실행 근거는 위 리뷰 시점으로 보존한다.

## 후속 티켓의 시작·완료 책임

| 티켓 | #19에서 넘길 것 | 그 티켓에서 끝낼 것 |
| --- | --- | --- |
| #25 초기 | 독립/전체 명령, 현재 적용표, 기존 CI·보고서 위치 | 결과 읽기·실패 원인 판단 절차와 구조/Docker 검증 구분. 이미 연결된 workflow·업로드를 다시 만들지 않음 |
| [#20 상세 명세](order-usecases-spec.md) | HTTP·application·이름/폴더 검사 기반, 목표 컨벤션 | 실제 UseCase/Coordinator·HTTP 배치 정리, 관련 검사 활성화와 기존 API 계약 보존. 상세 계획 작성, 구현·활성화는 아직 하지 않음 |
| #21 | 저장 포트·구현 경계, config 예외, SQL 유지 계약 | 실제 저장 구현 배치·의존 연결과 관련 규칙 활성화, 저장·주입 계약 보존 |
| #23 | 순수 매칭과 실행기 구분, 현재 상태 변경·콜백·실패 흐름 | 가변 주문장 소유·접근, 순서·실패 후 후속 작업 검증 |
| [#22 상세 명세](immutable-db-contracts-spec.md) | 불변 상태 전이와 DB 원자적 갱신 유지 계약 | 기존/보강 사례를 대조하여 원본·한도·예약/해제 경쟁·정산 롤백의 빈틈만 보강. SQL·각 트랜잭션 단위 유지 |
| #24 | 최신 자연어 흐름과 코드 링크, 주석 유지/축약 기준 | 핵심 계약을 보존하며 실제 주석·학습 설명 정리 |
| #25 최종 | 각 티켓의 활성화·검증 결과 | 최종 적용표·CI·결과 읽기 절차 재확인. 초기 연결만으로 티켓을 완료하지 않음 |

기존 순서 **#19 → #25 초기 → #20 → #21 → #23 → #22 → #24 → #25 최종**을 유지한다. Projects 현재 상태는 토큰의 `read:project` 권한 부족으로 확인하지 못했으며, 이 명세는 보드를 갱신한 기록이 아니다.

## 작은 구현 단위와 #19 완료 조건

**첫 단위:** 기존 컨벤션 초안을 최신 합의로 정리해 `engineering/conventions-design.md`에 넣는다. Bean 조립·일반 클래스 의미 리뷰·포트 선언·상태 분류의 수용 사례부터 대조한다. 제품 코드와 테스트를 고치거나 별도 TDD 절차를 만들지 않는다.

**두 번째 단위:** 흐름 초안을 현재 코드와 대조해 `engineering/flow-and-scope-contract.md`에 넣는다. 제출·취소뿐 아니라 체결별 정산·부분 실패·timeout·저장 원자성의 범위를 포함한다.

**세 번째 단위:** 이 명세의 적용표와 근거를 최종 갱신하고 README 링크를 연결한다. 이후 마무리 PR 리뷰·CI·병합 근거와 원격 #19 완료 기록을 연결한다.

아래 체크는 **로컬 문서 대조 결과**다. 원격 PR·CI·병합은 마지막 항목에 별도로 남긴다. 사람의 이해·승인 완료를 뜻하지 않는다.

- [x] 공통 컨벤션·개발 단계·실제 주문 정상/실패 흐름을 저장소 파일에 정리하고 소스와 대조했다.
- [x] 현재 적용·예제만 검증·후속 미구현의 차이를 다섯 운영 검사와 대조하고 담당 티켓을 연결했다.
- [x] 정상·위반·누락 탐지의 기존 테스트·명령·결과를 연결하며 실행 시점·커밋·미실행을 구분했다.
- [x] 구조 검사로 금액·DB 원자성·호출 순서·실제 DI 성공을 증명했다고 쓰지 않았다.
- [x] 명시한 포트·실행기·HTTP·조립 경계의 이유와 담당 검증을 연결했다. 이번에 새 광범위 제외를 추가하지 않았다.
- [x] 개인 경로·로컬 서버에 의존하는 링크를 새 저장소 문서에 넣지 않고 상대 링크·기준 커밋으로 연결했다.
- [ ] 마무리 PR의 리뷰·CI·병합과 #19 본문의 필수 완료 항목을 대조하고, 후속 작업 인계를 기록한다.

## 이번 마무리 구현 결과

| 변경 | 결과 | 검증 경계 |
| --- | --- | --- |
| 컨벤션 정리 | 로컬 초안을 최신 이름·폴더·Bean·도메인/저장 합의로 정리 | 이름 규칙의 업무 의미는 사람의 리뷰. 운영 이동·활성화는 #20~21 |
| 개발·주문 흐름 | 실제 Controller·서비스·worker·SQL·테스트를 연결하고 정상·거절·실패를 설명 | 코드·테스트 소스 대조. DB·주문을 이번에 실행한 결과가 아님 |
| 적용표·README | 현재 운영 다섯 검사와 적용표를 대조하고 독립/전체 명령·보고서를 연결 | 기존 실행 기록을 보존. 새 PR/CI는 미실행 |
| 문서 검증 | 상대 링크 92개(코드 링크 62개)의 존재와 목표 폴더 16곳을 대조. 예전 명세 보존·문서 전용 diff·HTML 원문 일치 확인 | 일회성 문서 대조이며 새 자동 검사 기반을 추가하지 않음 |
| HTML | 기존 읽기 화면에서 이번 명세·신규 문서와 원문을 연결 | 저장소 MD가 근거. 화면을 열었다는 사실은 사람의 이해·승인이 아님 |

구현 브랜치는 `docs/structure-check-completion/19`다. 현재 요청은 로컬 문서 구현·검증까지 수행하며, 다음 행동은 이 변경을 마무리 PR로 게시해 CI·리뷰·병합 근거를 연결하는 것이다.

실행한 문서 검증: 일회성 Python 대조에서 위 링크·폴더·변경 범위를 확인했고, `git diff --check`가 통과했다. 기존 HTML 빌더를 재실행해 저장소 명세·컨벤션·흐름·README와 화면 원문을 대조했다. 이 결과를 구조 테스트 317개의 새 실행 결과로 합산하지 않는다.

## Ask 문답 — 전체 역할·배치표의 처리

**질문:** “#19 마무리에서 예전 전체 클래스 역할·배치표도 전부 다시 조사할까? 추천은 현재 컨벤션·주문 흐름·검사 결과·후속 책임을 정리하고, 예전 배치표는 #20~21의 이동 참고자료로 남기는 거야.”

- **AI 추천·근거:** 현재 계약·검증 근거를 먼저 정리한다. 당시 배치표를 이름 검사의 전 클래스 등록표로 복원하면 폐기한 역할 추론과 관리 비용을 다시 들일 수 있다. 이동 참고자료의 최신 파일 대조는 #20~21 착수에서 수행할 수 있다.
- **대안:** 전체 클래스 역할·배치표도 최신 코드로 다시 조사한 뒤 #19를 마무리한다. 선택하면 문서 작업의 추가 완료 조건으로 넣되, 자동 검사에 클래스별 등록을 요구하지 않는다.
- **사용자 답변·이유:** 선택 질문에 직접 답변은 없었다. 이후 사용자는 “현재 #19는 완료한거고, 이제 md 정리밖에 안남은거야?”로 범위를 확인한 뒤 `spec-implementer`로 구현을 요청했다. 선택 이유·이해 완료를 추측하지 않는다.
- **진행 가정:** 현재 문서 정리 범위로 구현했고 전수 재조사는 추가하지 않았다. 이 가정을 선택지에 대한 사용자 답변으로 기록하지 않는다. 실제 이동 때 #20~21에서 대상 코드의 이름·배치를 대조한다.
- **수용 사례 반영:** 배치표를 역사·이동 참고로 남길 경우 현재 규칙과 구분한다. 재조사를 선택하면 현재 파일 목록과 대조했다는 근거까지 추가한다. 어느 안에서도 일반 클래스의 의미를 자동 판정한다고 주장하지 않는다.

<!-- ISSUE19_COMPLETION_SPEC_END -->

# ARCH-05 개별 규칙 상세 명세 — 이름·폴더 검사와 실행 분리

**상태: 개별 규칙과 명시적 Bean 조립 검사 구현·검증 완료.** 2026-10-01, [이슈 #19](https://github.com/0Chord/coin-exchange/issues/19)와 [PR #32](https://github.com/0Chord/coin-exchange/pull/32)의 `fa85119` 이후 변경이다. 개별 이름·폴더 규칙은 원격 PR에 반영됐으며, 아래 Bean 조립 규칙은 사용자와 추가 합의했다. 이전 명세는 뒤에 보존한다.

목표는 **새 파일을 일일이 등록하지 않고, 이름·어노테이션·상속으로 확인할 수 있는 규칙과 실제 폴더 제한을 지키는 것**이다. 각 규칙을 사람이 읽고 정상·위반 사례로 판단할 수 있어야 한다.

## 먼저 읽을 확정 범위

**이번 #32는 기존 architecture-tests 모듈에서 개별 ArchUnit 규칙을 만들고 기존 JUnit·Gradle로 실행한다. 실제 폴더 검사는 별도로 유지한다.** 넷플릭스의 규칙 작성·실행 분리를 참고하되, 공용 배포를 위한 Nebula 도입은 후속으로 둔다.

| 이번에 만들 결과 | 자동 검사의 경계 |
| --- | --- |
| Controller, UseCase, Store 등 명시적 단서의 이름·위치 검사 | 모든 클래스의 업무 역할을 알아내지는 않는다. |
| 정확한 허용 소스 루트·폴더와 package 일치 검사 | 허용되지 않은 하위 폴더도 위반이다. 클래스 없는 파일도 검사한다. |
| 실제 Store 포트 구현 관계에 따른 저장 영역 검사 | 이름의 업무 단어로 영역을 추측하지 않는다. |
| 정상·위반·누락 예제로 검사기의 탐지력 검증 | 실제 운영 코드 전체가 새 컨벤션을 준수한다는 뜻은 아니다. |

**합의한 선택:** 허용 폴더의 일반 `OrderWorker`·`OrderManager`처럼 단서가 없는 이름은 이름 검사에서 제외하고, 원본의 폴더·package는 자동 검사한다. 역할·이름의 적절성은 리뷰한다. 클래스별 등록과 미분류 자동 실패를 요구하지 않는다. 이름에 해당하는 규칙이 여러 개면 각각 검사한다. 별도 Bean 조립 금지는 이름 검사 대상 여부와 무관하게 적용한다.

| 새 클래스의 예 | 현재 계약 |
| --- | --- |
| 허용 폴더·package의 일반 `OrderManager` | 이름 검사 대상 없음. 파일 검사는 통과하며 업무 책임·이름은 리뷰 |
| 금지 폴더의 `OrderManager` | 파일 위치 위반 |
| `@Service OrderManager` | 별도 `ARCH-05/bean-registration` 위반 |
| 필수 출력·원본을 읽지 못함 | 준비 오류. 이름 검사 대상 없음과 구분 |

수집은 main 전체를 읽고 이름 규칙은 그중 해당 대상을 선택한다. 특정 이름 규칙의 대상이 0개인 것만으로 입력 누락이라고 판단하지 않는다. **‘OrderManager를 분류하지 못하면 실패한다’는 이전 계약은 현재 적용하지 않는다.** [현재 구현 흐름](architecture-05-review.md)의 첫 사례와 AUTO-25 테스트를 근거로 삼는다.

## 명시적 Bean 조립 — 추가 합의

업무 객체는 `app-api`의 `com.exchange.core.api.config`에서 `@Configuration`과 `@Bean`으로 조립한다. `…Service`라는 클래스 이름은 허용하지만, 업무 객체의 `@Service`·`@Component`·`@Repository` 자동 등록은 금지한다. 역할·접미사·폴더로 대상을 제한하지 않으므로, 역할을 모르는 `OrderWorker`도 자동 등록 어노테이션이 있으면 위반이다.

사용자 선택에 따라 `@RestController`·`@RestControllerAdvice`는 기존 자동 등록을 유지한다. 표준 대응 어노테이션인 `@Controller`·`@ControllerAdvice`, 조립 설정 `@Configuration`, 시작점 `@SpringBootApplication`도 허용한다. 해당 어노테이션과 금지 어노테이션을 함께 붙이면 금지 위반은 유지한다.

| 입력 | 기대 결과와 근거 |
| --- | --- |
| 어노테이션 없는 업무 객체 + 허용 config의 `@Bean` 메서드 | 통과. 객체 생성·연결을 config에서 명시함 |
| `@Service CancelOrderUseCase`, `@Component OrderWorker`, `@Repository` 저장 구현 | `ARCH-05/bean-registration` 위반. 이름이 맞아도 자동 등록은 금지 |
| Component를 포함하는 사용자 정의 합성 어노테이션이 붙은 업무 객체 | 같은 위반. ArchUnit의 기본 meta-annotation 판정을 사용함 |
| 표준 HTTP·Configuration·Boot 어노테이션 | 자동 등록 예외. 어노테이션 선언 자체는 Bean 객체가 아니므로 제외 |
| `@RestController @Service` 또는 `@Configuration @Repository` | 금지 위반. 허용 단서가 다른 금지 단서를 지우지 않음 |
| config 밖·다른 모듈·Configuration 없는 클래스의 `@Bean` | `ARCH-05/bean-factories` 위반. 메서드의 선언 소속을 검사 |
| `@Bean`을 포함하는 합성 어노테이션의 메서드 | 같은 소속 검사 적용 |
| Bean 메서드가 없는 유효한 클래스 | 팩토리 대상 없음. 모든 도메인 객체를 Bean으로 만들도록 요구하지 않음 |

이 두 규칙은 이름 검사와 독립된 작은 `ArchRule`로 작성한다. 기존 운영 출력 수집·누락 검증을 재사용하고, **현재 운영 코드에도 이 조립 검사만 즉시 활성화**한다. 이름·폴더 전체의 이행과 활성화는 #20~21이다. 검사에서는 Spring 컨텍스트를 시작하지 않으며, 실제 Bean 개수·주입 성공·임의 런타임 등록 전체를 증명하지 않는다.

이번 문답: 사용자 “Service 사용까지 금지하게 해야지 우리는 Bean으로만 DI조립할꺼야” → HTTP 객체도 config 조립으로 바꿀지 Ask → 사용자 “RestController, RestControllerAdvice는 그대로 가면 될 것 같아”. 따라서 업무 자동 등록 금지와 HTTP 예외를 함께 반영한다.

**첫 구현 단위는 컨트롤러 검사 한 묶음**이다. 전체 타입에서 후보를 고르고, 이름·어노테이션·위치를 확인하여 어떤 조건이 틀렸는지 보고한다. 아래 컨트롤러 수용 사례를 테스트 작성의 첫 입력으로 사용한다.

## 유지할 것과 제외할 것

| 유지 | 제외 | 제외하면서 줄어드는 보장 |
| --- | --- | --- |
| 기존 운영 클래스·main 원본 자동 수집과 입력 무결성 | 모든 타입에 정확히 하나의 역할 부여 | 단서가 없는 이름이나 업무 책임을 자동 판정하지 않는다. |
| 합의한 이름·모듈·package 조건 | Kotlin data/value/record를 해석한 전체 데이터 분류 | 이름이 없는 DTO와 data class의 업무 적절성은 리뷰한다. |
| 정확한 폴더 목록, 실제 package 구문 확인 | 생성 타입에 소유자의 역할을 상속시키는 그래프 | companion·lambda·파일 운반 타입의 소유 관계 완전성을 검사하지 않는다. |
| Store 구현과 포트 영역 비교 | 모든 .class와 원본의 일대일 연결 | 컴파일된 타입마다 실제 소스 경로를 입증하는 보장을 제외한다. 원본 파일 수집·폴더 검사는 유지한다. |
| 준비 오류·위반·대상 없음 구분 | 소스 루트별 이름 완화, 사용자 정의 합성 어노테이션의 재귀 해석 | 루트마다 이름 예외를 만들지 않는다. 임의 합성 어노테이션만 있는 클래스는 자동 선택을 보장하지 않는다. |

ARCH-01/02/03/04/06/08의 의존·호출 검사 입력은 그대로 유지한다. 아래의 이름 검사 대상 제외를 공통 수집기의 제외 설정으로 옮기지 않는다.

<details markdown="1">
<summary>검사 계약 펼치기 — 대상 선택, 이름, 모듈·package와 실제 폴더</summary>

## 개별 이름·위치 규칙

**입력은 기존 수집기가 읽은 전체 운영 타입과 타입별 모듈 소속이다.** 허용 package에 있는 타입만 먼저 고르지 않는다. 잘못된 모듈·package에 놓인 타입도 동일한 이름·어노테이션·상속 조건으로 선택한다.

표의 `…`는 비어 있지 않은 이름 부분이다. 예를 들어 `UseCase`, `PostgresStore`만 있는 이름은 불충분하다. 대상을 고를 때에는 먼저 접미사 자체를 확인하므로 이런 이름도 누락하지 않고 위반을 보고한다. 업무상 정확한 단어 선택은 리뷰한다.

| 검사 묶음 | 전체 입력에서 고르는 조건 | 검사할 조건 | 정확한 허용 영역 |
| --- | --- | --- | --- |
| 컨트롤러 | 이름이 `Controller`로 끝나거나 표준 Controller/RestController 어노테이션이 있음 | `…Controller` 이름과 표준 어노테이션 모두 필요 | app-api · `api/order/api` |
| 유즈케이스·내부 작업·조율 | 이름이 `UseCase`/`Service`/`Coordinator`로 끝남 | 비어 있지 않은 앞 이름. 구체 구현을 허용한다. `UseCase` 인터페이스는 같은 모듈·패키지에 이름이 대응하는 구체 `UseCaseImpl`이 직접 구현해야 한다. | UseCase·Service: app-api · `api/order/application`. Coordinator: app-api · `api/matching/application` |
| 계산·결정 | 이름이 `Calculator`/`Resolver`로 끝남 | 비어 있지 않은 앞 이름. 클래스 또는 일반 인터페이스 허용, enum·어노테이션 선언 거절 | domain-fee · `fee`, domain-order · `order` |
| 저장 포트 | 인터페이스 선언이고 이름이 `Store`로 끝남 | 어노테이션이 아닌 일반 인터페이스와 `…Store` 이름 | domain-order · `order`, domain-ledger · `ledger`, app-api · `api/matching/application/port` |
| 저장 구현 | 비인터페이스의 `Store` 접미사 또는 실제 내부 Store 포트 구현 관계 | 실제 포트 구현과 `Postgres…Store`/`Jpa…Store` 이름. enum·어노테이션 선언 거절 | 아래 Store 영역 매핑 적용 |
| 발행 포트·구현 | `Publisher` 접미사 또는 실제 내부 Publisher 포트 구현 관계 | 포트는 일반 인터페이스와 `…Publisher` 이름. 구현은 해당 영역의 포트를 구현 | matching 발행 포트의 `Persistent…Publisher`는 matching persistence, `NoOp…Publisher`는 matching publish에 둔다. trading 발행 포트의 `Kafka…Publisher`는 trading kafka에 둔다. 포트는 각 영역의 application/port에 둔다 |
| Spring Data 저장 인터페이스 | `Repository` 접미사 또는 실제 Spring Data Repository 상속 | 일반 인터페이스, `…Repository` 이름, 실제 Repository 상속 모두 필요 | app-api · `api/matching/infrastructure/persistence` |
| 조립 설정 | `Config` 접미사 또는 표준 Configuration 어노테이션 | `…Config` 이름과 Configuration 모두 필요 | app-api · `api/config` |
| 시작점 | 표준 SpringBootApplication 어노테이션 | `…Application` 이름 | app-api · 앱 루트 |
| HTTP 예외 처리 | 표준 ControllerAdvice/RestControllerAdvice 어노테이션 | `…ExceptionHandler` 이름 | app-api · `api/common` |
| 저장 엔티티 | 표준 Entity 어노테이션 | `…Entity` 이름 | app-api · order/ledger/matching의 infrastructure/persistence |
| HTTP 입력·출력 이름 | `Request`/`Response` 접미사. `ErrorResponse` 접미사는 별도 대상으로 구분 | 비어 있지 않은 앞 이름과 위치. 실제 DTO인지 추론하지 않음 | 일반 Request/Response: app-api · `api/order/api`. ErrorResponse: app-api · `api/common`만 허용 |

위 약식 경로는 `com.exchange.core` 아래다. 예: `api/order/application`은 `com.exchange.core.api.order.application`. package와 모듈은 둘 다 맞아야 한다. 하위 package를 암묵적으로 허용하지 않는다.

**어노테이션의 범위:** 직접 선언한 `org.springframework.stereotype.Controller`, `org.springframework.web.bind.annotation.RestController`, `org.springframework.context.annotation.Configuration`, `org.springframework.boot.autoconfigure.SpringBootApplication`, `org.springframework.web.bind.annotation.ControllerAdvice`/`RestControllerAdvice`, `jakarta.persistence.Entity`를 사용한다. RestController와 RestControllerAdvice는 각각 표준 대응 어노테이션으로 명시적으로 인정한다. 임의의 사용자 정의 meta-annotation을 따라가지 않는다.

SpringBootApplication의 표준 설정 의미를 인정하되, **Boot 시작점에는 Configuration 단서만으로 Config 검사까지 추가하지 않는다.** 이름 자체가 `…Config`면 Config 검사에도 해당한다. `@Service`/`@Component`만으로는 위 업무 역할을 선택하지 않는다.

**선언 형태 축소:** Kotlin class/object/data/value와 Java record의 업무 의미를 추가로 해석하지 않는다. JVM에서 직접 확인할 인터페이스·enum·어노테이션·abstract 조건만 사용한다. 따라서 정상 위치의 구체 `data class CancelOrderUseCase`는 data라는 이유만으로 거절하지 않는다.

### 생성 타입과 상속 자료의 경계

이름 규칙은 익명·로컬·synthetic 타입과 Kotlin 파일 운반 타입(`kotlin.Metadata.kind`의 2/4/5)을 제외한다. 이는 단순 플래그·헤더 확인에 한정하며 metadata 본문, data/value 판별, 소유 관계를 해석하지 않는다. 이름에 `$`가 있거나 `Kt`로 끝난다는 이유만으로 제외하지 않는다. 이름을 가진 중첩 클래스·companion은 자신의 명시적 단서가 있으면 검사하고, 바깥 타입의 역할은 물려받지 않는다.

이 제외는 이름 검사에만 적용한다. 원본 파일과 다른 ARCH의 의존 검사에는 그대로 포함한다. 잘못된 .class 파일을 읽은 실패는 준비 오류지만, 이름 검사에 쓰지 않는 Kotlin metadata 본문의 완전성을 별도로 보장하지 않는다.

Store/Publisher/Repository는 ArchUnit이 읽은 실제 상위 관계를 사용하며 간접 상속도 포함한다. 필요한 내부 상위 타입이 누락되었거나 해당 관계를 판정하는 상위 정의가 읽히지 않았다면 준비 오류다. 이 확인은 관계가 필요한 규칙에 한정한다. 다른 클래스의 업무 역할을 모른다는 이유는 준비 오류가 아니다.

### Store 구현의 영역 결정

| 실제 구현한 내부 포트의 모듈·정확한 package | 구현의 모듈·정확한 package |
| --- | --- |
| domain-order · `com.exchange.core.order` | app-api · `com.exchange.core.api.order.infrastructure.persistence` |
| domain-ledger · `com.exchange.core.ledger` | app-api · `com.exchange.core.api.ledger.infrastructure.persistence` |
| app-api · `com.exchange.core.api.matching.application.port` | app-api · `com.exchange.core.api.matching.infrastructure.persistence` |

비인터페이스 구현 타입에 대해서만 이 매핑을 적용한다. **영역의 비교 키는 `(모듈, package)`다.** main·extra 루트의 서로 다른 위치 ID가 같은 키를 가리키면 같은 영역이다. 각 원본의 루트·폴더 허용 여부는 별도로 검사한다.

같은 영역의 여러 Store 포트를 구현하면 허용한다. 서로 다른 영역의 포트를 함께 구현하면 저장 영역 위반이다. 잘못된 package에 선언된 포트는 포트 위치 위반이며, 구현에서도 허용 매핑을 찾지 못한 위반을 보고한다. 읽을 자료가 없는 준비 오류와 실제로 잘못 선언한 위반을 구분한다. 포트의 업무 이름으로 정답 영역을 추측하지 않는다.

## 실제 폴더와 package

**6개 모듈·16개 정확한 폴더를 유지한다.** 기본 루트는 `src/main/kotlin`. 아래 모든 약식 경로는 그 루트의 `com/exchange/core/` 아래이며, ‘앱 루트’만 `com/exchange/core` 자체다.

| 모듈 | 허용 폴더 |
| --- | --- |
| app-api | 앱 루트 |
| app-api | `api/config` |
| app-api | `api/common` |
| app-api | `api/order/api` |
| app-api | `api/order/application` |
| app-api | `api/order/infrastructure/persistence` |
| app-api | `api/ledger/infrastructure/persistence` |
| app-api | `api/matching/application` |
| app-api | `api/matching/application/port` |
| app-api | `api/matching/infrastructure/persistence` |
| app-api | `api/matching/infrastructure/publish` |
| domain-common | `common` |
| domain-fee | `fee` |
| domain-order | `order` |
| domain-ledger | `ledger` |
| domain-matching | `matching` |

Gradle의 실제 main 원본 목록에 포함된 Kotlin·Java 파일을 기존 구문 파서로 읽는다. 폴더는 package 경로와 정확히 일치해야 하며, 파일명과 클래스명 일치를 새로 강제하지 않는다. 클래스 없는 Kotlin 파일도 폴더와 package를 검사한다. `application/internal`은 별도로 허용하지 않았으므로 위반이다.

새 폴더·루트는 **한 프로젝트 정책 목록**에 경로와 이유를 추가한다. 새 클래스는 등록하지 않는다. 같은 모듈·package를 두 루트에 허용해도 이름 규칙은 동일하다. 비어 있는 기본 Java 루트와 실제 Java·생성 소스의 기존 구분, 루트 생산 작업과 실제 main 입력의 검증을 유지한다.

경로 형식 오류, 중복 등록, 소속 중복, 파일 누락·읽기 실패와 별칭 경로에 대한 기존 검증을 보존한다. 정책의 루트·폴더에는 역할 집합과 DTO 이름 예외를 두지 않는다. 폴더 허용 목록과 개별 이름 규칙의 허용 영역은 같은 프로젝트 정책을 참조하되, 폴더 자체가 업무 역할을 결정하지 않는다.

</details>

## 입력 → 검사 → 보고 흐름

1. 기존 Gradle 연결로 운영 main 산출물, 모듈 소속, 실제 원본·소스 루트와 프로젝트 경로 정책을 받는다. 테스트·벤치마크 산출물은 운영 대상에 섞지 않는다.
2. 기존 수집 오류와 정책의 누락·중복을 확인한다. 원본의 읽기·구문 오류도 준비 오류로 모은다. 준비가 실패하면 **전체 검사 성공**을 내지 않는다.
3. 준비된 전체 운영 타입에서 규칙마다 대상을 고른다. 같은 타입에 여러 규칙이 해당하면 각각 평가한다. 별도로 모든 원본의 허용 폴더와 package를 검사한다.
4. 규칙별 선택 대상, 기대 조건, 실제 위반을 보고한다. 수집한 원본 경로는 파일 검사에서 표시하고, 타입의 전체 원본 경로를 증명하지 못했다면 추측하여 표시하지 않는다.

```mermaid
flowchart TD
    A[운영 타입·모듈·원본·정책 받기] --> B{입력과 정책을 읽을 수 있는가}
    B -->|아니오| C[준비 오류와 실패 보고]
    B -->|예| D[규칙별 대상 선택과 ArchUnit 평가]
    B -->|예| E[원본 폴더와 package 검사]
    D --> F[규칙별 대상·조건·결과 보고]
    E --> F
    F --> G[위반 없음·위반·대상 없음 구분]
```

| 결과 | 의미와 실패 기준 |
| --- | --- |
| 준비 오류 | 자료를 못 읽었거나 필수 입력이 빠졌다. 전체 성공으로 표시하지 않으며 원인을 보고한다. |
| 규칙 위반 | 선택한 대상이 조건을 어겼다. 운영 검사는 실패해야 한다. 위반 예제 테스트는 의도한 위반을 확인해야 성공한다. |
| 위반 없음 | 선택한 대상은 해당 조건을 지켰다. 업무 의미·금액·DB 동작 검증으로 확대하지 않는다. |
| 대상 없음 | 유효한 입력은 있으나 해당 개별 이름 규칙의 대상이 0개다. 선택 규칙의 탐지력을 증명한 것으로 표시하지 않는다. |
| 운영 미적용 | #19/#32의 새 ARCH-05는 예제로 검증한다. #20~21의 이행·활성화 전에는 운영 준수 완료로 표시하지 않는다. |

개별 규칙의 빈 대상은 선택적 규칙의 `allowEmptyShould` 등으로 명시적으로 다룬다. 전체 검사에서 빈 대상 허용을 일괄 켜지 않는다. 기존 필수 운영 모듈의 빈 산출물과 빈 전체 수집은 준비 오류로 유지한다. 입력은 유효하지만 모든 타입이 이름 규칙 대상 밖이라면 파일 검사는 수행한다.

보고는 **예제/운영 구분, 규칙 ID·읽을 수 있는 이름, 선택한 대상 수와 타입명, 조건과 실제 위반**을 제공한다. `ARCH-05/controller-name`, `ARCH-05/controller-annotation`, `ARCH-05/controller-location`처럼 기존 ARCH-05 아래에서 식별한다. 위반마다 별도의 역할 추론 자료형을 만들지 않으며 ArchUnit의 평가·실패 설명과 Gradle 보고서를 사용한다.

<details markdown="1">
<summary>수용 사례 펼치기 — 먼저 만들 컨트롤러 검사와 남은 회귀</summary>

## 정상·위반·누락 사례와 기대값의 근거

아래는 **테스트로 옮길 계약이며 실행 결과가 아니다.** 정상·위반 예제는 선택된 타입명까지 확인한다. ‘아무 위반 하나가 있다’만으로 성공 처리하지 않으며, 의도한 타입과 조건의 위반이 실제 평가 결과에 있어야 한다.

### 첫 구현 단위: 컨트롤러

표의 파일 입력은 루트·폴더·package가 일치하도록 준비한다. 이를 어기는 사례는 파일 검사에서 따로 검증한다.

| 입력 | 기대 결과 | 이유 |
| --- | --- | --- |
| app-api order/api의 `@RestController OrderController` | 선택됨. 이름·어노테이션·위치 위반 없음 | 세 조건을 모두 지킴 |
| 같은 위치의 `@RestController OrderHandler` | 선택됨. controller-name 위반 | 이름이 틀려도 어노테이션으로 발견 |
| 같은 위치의 어노테이션 없는 `OrderController` | 선택됨. controller-annotation 위반 | 이름만으로도 발견하고 빠진 어노테이션을 검사 |
| 같은 위치의 `@RestController Controller` | 선택됨. controller-name 위반 | 대상 선택에서 비어 있는 앞 이름을 누락하지 않음 |
| app-api의 허용된 order persistence에 정상 어노테이션·이름을 둠 | 선택됨. controller-location의 package 위반 | 폴더 자체가 허용돼도 Controller의 위치는 아님 |
| domain-order/order에 정상 어노테이션·이름을 둠 | 선택됨. controller-location의 모듈·package 위반 | 정답 모듈 밖에서도 선택해야 함 |
| 허용된 application의 `OrderWorker`만 있는 유효한 입력 | 컨트롤러 대상 없음. 파일 검사 수행 | 업무 역할을 추론하거나 미분류 위반을 만들지 않음 |
| 잘못된 이름의 Controller가 있는 입력에 동일 영역의 빈 extra 루트 정책을 추가 | 원래 controller-name 위반 유지 | 루트 추가로 이름 조건이 완화되지 않음 |

### 남은 이름·관계 검사

| 입력·짝 예제 | 기대 결과와 근거 |
| --- | --- |
| application에 새 `CancelOrderUseCase` 추가 / 허용된 persistence로 이동 | 등록 없이 선택하여 정상 / UseCase 위치 위반. fixture에 새 운영 클래스를 복제하지 않음 |
| 짝이 없는 `interface CancelOrderUseCase`, 이름이 `UseCase`뿐인 클래스 / 정상 구체 UseCase 또는 직접 구현체가 있는 계약 | 각각 선언 형태·이름 위반 / 정상. 접미사 선택과 형태 검사를 분리하여 확인 |
| 정상 `data class CancelOrderUseCase`, 단서 없는 `data class InternalState` | data라는 이유만으로 거절하지 않음. 각각 해당 이름 규칙 / 이름 규칙 미적용과 파일 검사 |
| Service·Coordinator·Calculator·Resolver의 정상 위치 / 다른 허용 위치 | 각 묶음이 정상 대상을 선택하고 위치 반례를 보고함. Calculator/Resolver의 일반 인터페이스 정상 예제도 포함 |
| 정상 내부 Store 포트와 실제 구현 / 이름이 잘못된 실제 구현 | 정상 / 실제 상속으로 선택한 구현의 이름 위반. 단순 접미사 선택만으로 구현을 놓치지 않음 |
| `PostgresSomethingStore`지만 실제 포트 구현이 없음 | 선언·구현 관계 위반. 기술 접두사만으로 정상 구현으로 인정하지 않음 |
| ledger 포트 구현을 허용된 order persistence에 둠 | Store 구현 영역 위반. 실제 포트의 모듈·package에 근거함 |
| 같은 Store 영역의 포트 둘을 구현 / order·ledger 포트를 함께 구현 | 정상 / 영역 충돌 위반. 역할 분류 순서가 아니라 매핑한 영역으로 판단 |
| 같은 Store 영역을 main·extra 루트의 서로 다른 ID로 허용 | 정상. 각 파일의 루트 검사는 수행하고 영역은 모듈·package로 통합 |
| 읽을 수 있지만 허용 package 밖에 있는 Store 포트와 그 구현 | 포트 위치·구현 매핑 위반. 자료 누락인 준비 오류로 오인하지 않음 |
| Publisher 포트와 Persistent/NoOp/Kafka 구현 / 이름·포트 영역·구현 위치를 어긴 구현 | 정상 / 해당 이름·영역·위치 위반. 접미사·실제 구현 관계 양쪽의 선택 경로를 검증 |
| Repository 상속·이름·위치를 모두 지킨 인터페이스 / 조건 하나씩 제거 | 정상 / 해당 이름·선언·위치 위반. 상속만 있는 잘못된 이름도 발견 |
| 정상 Config / Config 이름만 있는 클래스 / Configuration을 붙인 잘못된 이름 | 정상 / 어노테이션 위반 / 이름 위반. 선택 단서 양쪽 검증 |
| 앱 루트의 정상 SpringBootApplication | 시작점 정상, Configuration의 표준 의미만으로 Config 규칙에 선택되지 않음 |
| 표준 Advice·Entity, Request/Response/ErrorResponse의 정상 / 조건 하나씩 위반 | 각 이름·위치 조건의 정상과 반례를 확인. 단서 없는 DTO를 전부 추론하는 검사로 확대하지 않음 |
| Config와 Controller 단서가 함께 있는 한 타입 | 해당 규칙들을 모두 실행. 일반 roleConflict 준비 오류와 규칙 간 우선순위로 위반을 지우지 않음 |
| 익명·synthetic 타입, Kotlin 파일 운반 타입 / 직접 선언한 이름이 `ForgedKt`인 타입 | 앞의 타입은 이름 검사 제외, 원본 검사는 유지. 후자는 문자열만으로 제외하지 않음 |

### 원본·준비·Gradle 회귀

| 입력 | 기대 결과와 근거 |
| --- | --- |
| package를 유지하고 파일만 다른 허용 폴더로 이동 | 실제 폴더/package 불일치. 컴파일된 package만으로 통과 불가 |
| `application/internal`에 새 파일 / 클래스 없는 Kotlin 파일을 금지 폴더에 추가 | 정확한 허용 폴더 위반. 타입 선택과 무관하게 실제 원본 자동 포함 |
| 허용되지 않은 소스 루트 / 생산 작업이 정책과 다른 생성 루트 | 루트 조건 위반. 허용 폴더 목록만 확인하여 통과하지 않음 |
| 전달된 원본 삭제·읽기 실패·구문 오류, 손상된 .class | 준비 오류. 부분 결과가 있어도 전체 성공으로 표시하지 않음 |
| 빈 전체 수집, 필수 모듈 누락·빈 산출물, 중복 클래스·원본 소속 | 기존 수집 준비 오류 보존. 역할별 최소 개수를 새로 만들지는 않음 |
| 잘못된 정책 경로·중복·필요한 Store 매핑 누락 | 정책 준비 오류. 업무 클래스 미분류와 구분 |
| 필요한 상위 정의 누락 / 실제 읽은 정상 간접 상속 | 해당 관계의 준비 오류 / 정상 판단. 상속을 확인하지 않고 통과시키지 않음 |
| 예제의 위반 타입이 선택되지 않아서 위반 0건 | 예제 테스트 실패. 대상명과 해당 위반을 함께 확인하기 때문 |
| 원본 파일 추가·수정, 정책만 수정, 새 허용 루트 연결 | 기존 Gradle 입력·재실행 경로를 통해 변경 포함. 오래된 성공 결과 재사용 방지 |
| 기존 ARCH 검사에 이름 검사 제외 타입이 남아 있음 | 기존 의존·호출 검사 입력과 결과 보존. 이름 필터가 공통 입력을 줄이지 않음 |

</details>

## 기존 코드에서 바꿀 책임

다음 책임으로 구현했다. 개별 규칙은 `NamingRules`의 독립된 `ArchRule` 함수로 제공한다.

| 현재 코드 | 이번 변경 책임 |
| --- | --- |
| `rules/NamingRules.kt` | 전체 분류·미분류·역할 우선순위 처리를 개별 `ArchRule` 작성으로 대체. 가까운 규칙을 같은 파일에 두고, Store 영역 같은 조건만 작은 `ArchCondition`/함수로 작성 |
| `support/NamingTypeFacts.kt` | Kotlin metadata 본문 해석, 외부 전체 재탐색, 생성 타입 소유 그래프 제거. 필요한 단순 대상 필터와 실제 상속 확인만 해당 규칙 가까이에 둠 |
| `support/NamingPlacementScope.kt` | 기존 입력 준비와 모듈 소속 유지. `TypeClassification`, 생성 소유 결과, 전 타입 역할 성공 전제 제거 |
| `policy/ProjectLayoutPolicy.kt` / `PortPlacementPolicy.kt` | 경로·이유·소스 루트와 규칙별 허용 영역·Store 매핑 유지. `NamingRole` 전 목록 검증, 폴더의 roles·dataNames와 모든 역할의 등록 요구 제거 |
| `rules/NamingPlacement.kt` | 입력 준비 → 개별 규칙 평가 + 원본 검사 → 결과 보고의 연결로 단순화. .class/원본 전체 연결 그래프 제거 |
| `support/SourcePlacement.kt` / `SourcePackageParser.kt` | 실제 폴더·package 구문·읽기 오류 검사 유지. 역할 조건을 제거한 경로 정책을 사용 |
| `architecture-tests/build.gradle.kts`와 main 입력 스크립트 | 기존 main 출력·원본·정책 입력 연결과 기본 보고서 유지. 원본 구문 파서가 쓰는 Kotlin compiler 의존성을 역할 해석 제거만으로 삭제하지 않음 |

공통 규칙 작성·평가는 ArchUnit의 `ArchRule`·선택 조건·`evaluate/check`를 사용한다. 규칙을 예제와 후속 운영 검사에서 같은 함수로 호출한다. 새로운 역할 DSL, 클래스 등록 시스템, 공용 실행 플러그인, 생성 관계 해석기를 이번 결과로 만들지 않는다.

## 기존 테스트와 PR 리뷰 처리

| 현재 보장·지적 | 후속 구현에서 할 일 |
| --- | --- |
| 미분류 Helper/Manager 거절, data/value/record 분류, 생성 소유 그래프 관련 테스트 | 더 이상 요구하지 않는 계약임을 명시하고 해당 테스트·사용처 제거 또는 변경. 허용 폴더의 단서 없는 타입 정상 사례와 이름 대상 없음 검증으로 대체 |
| 정상·위반 이름과 실제 폴더, 입력 누락·손상, Gradle 재실행 | 새 규칙 구조로 기대값을 맞추어 유지. 다른 ARCH의 테스트는 변경하지 않음 |
| [다른 루트의 DATA/ANY 조건이 HTTP 이름 위반을 지운 리뷰](https://github.com/0Chord/coin-exchange/pull/32#discussion_r4115831001) | 전체 DTO 추론 자체가 제외되므로 원래 DATA/HTTP 기대값은 의도적인 보장 변경. 별도로 ‘extra 루트를 추가해도 Controller 이름 위반이 유지됨’을 회귀 검증 |
| [동등한 Store 위치 ID를 모호하다고 거절한 리뷰](https://github.com/0Chord/coin-exchange/pull/32#discussion_r4115831004) | 유지하는 Store 계약의 결함 수정 대상. 모듈·package 기준 통합, 복수 루트 정상·다른 영역 충돌 반례로 검증 |

**Store 동등 영역 결함은 회귀 테스트로 수정했고, DTO 추론 지적은 합의한 보장 변경으로 처리했다.** extra 루트가 활성 Controller 이름 조건을 완화하지 않는 회귀도 통과했다. 기준 `4e4956e` 이후 현재 작업 파일에서 검증했으며 이전 551개 기록은 이번 근거로 재사용하지 않는다.

## 작은 구현 단위와 검증 방법

| 순서 | 결과와 완료 증거 |
| --- | --- |
| 1. 컨트롤러 한 묶음 | 위 첫 수용 사례로 테스트 작성 → 기대값 검토 → 개별 규칙 구현 → 선택 대상과 실패 이유 확인. 전체 역할 분류를 호출하지 않아도 동작해야 함 |
| 2. 남은 이름·저장 관계 | 표의 남은 규칙과 Store 영역 회귀를 같은 방식으로 옮김. 규칙 간 중복 선택과 빈 대상 구분 확인 |
| 3. 폴더·입력 연결 정리 | 정확한 경로 검사 보존, 역할·생성 그래프 의존 제거, 원본 추가·정책 변경 재실행 확인 |
| 4. 전체 회귀와 설명 | 기존 ARCH 테스트와 거래 테스트를 실행하고, 실제 결과에 맞춰 HTML·PR의 보장 변경과 결함 수정 내역 설명 |

최종 실행은 `./gradlew build --offline --continue`다. 아키텍처 317개(ARCH-05 예제·회귀 79개 + 기존 검사 237개 + 운영 Bean 조립 검사 1개)를 실행하여 실패·오류·skip 없이 통과했다. 변경하지 않은 제품 test 작업은 UP-TO-DATE였으며 기존 243개 기록을 이번에 재실행했다고 하지 않는다. 관련 단위만 실행할 때는 다음 명령을 사용한다.

```sh
./gradlew :architecture-tests:test --tests '*NamingPlacement*' --tests '*SourcePlacementContractTest'
./gradlew :architecture-tests:test
./gradlew test
```

보고서는 `architecture-tests/build/reports/tests/test/index.html`과 `architecture-tests/build/test-results/test/`를 확인한다. 정상 예제 통과뿐 아니라 **위반을 의도한 조건으로 탐지했는지와 준비 오류를 성공으로 바꾸지 않았는지**가 완료 근거다. 새 규칙에 관한 테스트 클래스명을 변경하면 위 선택 실행 명령도 맞춘다.

새 업무 클래스를 기존 구조에 추가할 때마다 fixture에 복제하지 않는다. 새 구조적 조건·예외를 도입하거나 검사기의 누락을 발견했을 때 규칙과 예제를 갱신한다. 사용자 리뷰는 이름이 책임을 설명하는지, 허용 영역 이동이 업무상 맞는지, 단서 없는 타입이 기존 경계를 우회하는지에 집중한다.

## 이후 실제 Nebula 도입으로 확장한다면

넷플릭스에서 가져온 것은 **개별 규칙 작성과 실행·배포 책임의 분리**다. 공개 구조는 일반 `ArchRule`을 규칙 라이브러리에 두고 Nebula로 실행·보고한다. 등록 대상은 검사 규칙이며 업무 클래스 전체 목록이 아니다. [Netflix 기술블로그](https://netflixtechblog.com/scaling-archunit-with-nebula-archrules-b4642c464c5a), [Nebula 공식 작성·실행 가이드](https://github.com/nebula-plugins/nebula-archrules-plugin)

두 번째 저장소에서 같은 규칙을 함께 관리할 필요가 생기면 공통 규칙 하나를 골라 공식 library/runner와 고정 버전으로 실험한다. 거래소 전용 폴더 정책과 실제 원본 검사는 로컬에 남긴다. source set, 의존 클래스, 모듈 누락, 로컬·CI 결과와 제품 실행 의존성 분리를 확인한 뒤 공유 범위를 정한다.

**이번 PR에서는 도입하지 않으며 호환성도 미검증이다.** 현재 Gradle 9.5.1·Java 25·Kotlin 2.3.21·ArchUnit 1.4.2를 유지한다. Nebula의 공개 테스트 목록만으로 이 조합을 검증했다고 주장하지 않는다. [공식 호환성 테스트 목록](https://github.com/nebula-plugins/nebula-archrules-plugin/blob/main/nebula-archrules-gradle-plugin/src/test/kotlin/com/netflix/nebula/archrules/gradle/SupportedGradleVersions.kt)

## 명세 준비와 구현 완료 기준

**명세 준비 완료:** 이번 적용 방향, 남길 조건·제외할 보장, 대상과 실패 흐름, 수용 사례, 수정 대상과 첫 구현 단위를 정했다. 현재 구현을 막는 추가 사용자 선택은 없다. 새로 드러나는 기술 문제가 보장을 바꾸면 그때 해당 항목을 논의한다.

로컬 구현에서 확인한 완료 조건은 다음과 같다.

- [x] 개별 규칙이 전체 역할 분류 없이 정상·위반·빈 대상 예제를 평가한다.
- [x] 이름·모듈·package와 정확한 원본 폴더 검사가 각각 수용 사례를 만족한다.
- [x] Store 동등 영역 결함이 수정되고 루트 추가가 활성 이름 규칙을 완화하지 않는다.
- [x] 미분류 자동 거절·Kotlin 세부 분류·생성 소유 그래프의 요구와 사용처를 제거한다.
- [x] 입력 오류와 Gradle 변경 재실행, 기존 ARCH와 거래 테스트의 회귀를 확인한다.
- [x] 실제 결과와 줄어든 보장을 HTML·PR 갱신용 설명에 반영하고 두 리뷰의 처리 방식을 구분했다. 원격 게시·CI·리뷰 상태는 PR에서 별도로 확인한다.

**#19/#32의 끝은 검사기와 예제 검증이다.** #20~21에서 실제 제품 이름·폴더를 이행하고 운영 ARCH-05를 활성화한다. 이번 PR은 거래 동작·DB 원자적 갱신·다른 병합된 ARCH 검사를 재설계하지 않는다. PIT·SonarQube·Trivy와 공용 규칙 배포는 별도 작업이다.

<!-- ARCH05_PRE_SIMPLIFICATION_HISTORY_START -->

# 이전 자동 분류 명세 · 현재 적용하지 않음

**아래는 개정 전 계약을 보존한 기록이다.** 모든 타입의 역할 분류와 미분류 실패는 현재 범위에서 제거했다. 따라서 아래의 `OrderManager → unclassified` 기대값과 당시 테스트 수는 현재 판단 근거가 아니다. 현재 계약은 이 문서 앞부분의 개별 규칙 명세와 [현재 구현 흐름](architecture-05-review.md)을 따른다.

## 당시 명세: 구조 검사 — #19 · ARCH-05 공통 규칙으로 이름과 배치 검사

상태: **규칙 기반 자동 분류 구현 · 로컬 검증 완료**. 대상은 [PR #32](https://github.com/0Chord/coin-exchange/pull/32)다. `3250fd2`에서 확정한 아래 계약을 바탕으로 클래스별 `NamingBinding` 입력을 제거했다. 현재 코드·자연어 흐름과 551개 전체 회귀 결과는 [구현 리뷰](architecture-05-review.md)에서 확인한다. 원격 CI·독립 리뷰·병합은 별도 상태이며, ARCH-04 이하 이전 기록은 보존한다.

## 먼저 볼 내용

**클래스를 추가할 때마다 검사 설정에 이름을 적지 않는다.** 전체 main 코드를 자동 수집하고 공통 규칙으로 역할을 분류한 다음, 이름·모듈·package·실제 소스 폴더를 검사한다.

예를 들어 주문 `application` 폴더에 `AmendOrderUseCase`를 추가하면, 기존 UseCase 규칙으로 자동 검사한다. `NamingBinding` 추가나 `NamingFixtures.kt` 수정은 필요 없다. 새 기능의 동작 테스트는 별개이며, 새로운 역할·폴더를 도입하거나 검사기의 누락을 보완할 때만 정책·검사기 테스트를 바꾼다.

| 이번에 바꾸는 것 | 유지하는 것 | 자동 판단하지 않는 것 |
| --- | --- | --- |
| 클래스별 역할·기능·정확한 이름·위치 등록 제거 | 전체 대상 수집, 누락·손상 탐지, 정확한 폴더 허용 목록 | 업무 책임과 정확한 업무 이름의 타당성 |
| 일반 클래스·DTO·중첩 타입·함수 운반 타입 자동 분류 | 실제 package와 원본 폴더 일치, 소스 루트·생산 작업 검사 | Calculator를 Resolver로 바꾼 것이 의미상 옳은지 |
| 미분류·역할 충돌을 실패로 보고 | config 조립, domain-* 코어 유지, 운영 적용은 #20~21 | 두 허용 영역 사이에서 객체의 업무 소속을 바꾼 것이 옳은지 |

**사용자 결정:** 공통 규칙으로 형식·위치를 검사하고, 업무 책임·정확한 이름은 리뷰한다. 이를 보완한다는 이유로 모든 클래스의 등록표나 사용자 정의 역할 어노테이션을 다시 요구하지 않는다. 아래 분류표와 세부 출력 항목은 이 선택을 실행 가능한 계약으로 구체화한 추천 설계다.

## 개정 전 구현과 변경 책임

| 현재 파일·심볼 | 확인한 사실 | 개정 방향 |
| --- | --- | --- |
| `support/NamingPlacementScope.kt` · `NamingBinding`, `prepare` | 발견한 일반 타입이 bindings에 없으면 준비 오류다. exactName·technology·location을 외부에서 받는다. | 발견 타입에서 분류 결과를 만들고 분류 근거를 남긴다. 클래스별 입력 목록을 제거한다. |
| `rules/RoleNamingPlacement.kt` | 등록된 기대 이름·위치를 실제 타입과 비교한다. | 분류 규칙의 이름·선언 형태·허용 위치 조건을 적용한다. |
| `policy/ProjectLayoutPolicy.kt` | 6개 모듈·16개 정확한 폴더와 역할 목록이 있다. bootstrap/common은 onlyTypes 제한이다. | 폴더 목록은 유지한다. 일반 분류 정책과 연결하고 구체 클래스 onlyTypes 제한을 역할 조건으로 바꾼다. |
| `rules/NamingPlacement.kt` | 타입과 원본을 연결한 뒤 등록된 location의 sourceRoot까지 비교한다. | 타입별 location 대신 분류 규칙과 폴더 정책의 허용 root를 비교한다. |
| `support/MainSourceSnapshot.kt`, `SourcePlacement.kt`, `SourcePackageParser.kt`, `gradle/main-sources.gradle.kts` | main 원본 독립 수집·실제 구문 파싱·소스 경로 검사가 구현돼 있다. | 이 기반을 재사용한다. 분류 정책 변경도 Gradle 입력으로 추적한다. |
| `NamingPlacement*Test`, `SourcePlacementContractTest`, naming fixtures | 등록 기반 정상·위반·누락 사례를 검증한다. | 새 계약에 맞는 기대값으로 전환하고, 등록 없이 새 타입이 추가되는 통합 사례를 보완한다. |

현재 실제 코드의 `SubmitOrderRequest`·`MatchingResponse`는 Kotlin data class, `MatchingEventEntity`는 JPA Entity, `MatchingEventRepository`는 JpaRepository 상속 인터페이스다. 최상위 변환 함수와 도메인 sealed interface·value class·가변 객체도 존재한다. 이 형태를 다루되 파일·클래스 목록을 정답표로 복제하지 않는다.

기존 525개 전체 빌드·마지막 정책 12개 재검증과 PR의 기존 CI 통과는 **등록 기반 구현의 근거**다. 개정 구현의 통과 근거로 재사용하지 않는다. 이전 기록은 `1a5e377` 커밋에 보존된다.

## 범위와 유지할 설계

- **이번 PR/#19:** 자동 분류와 공통 이름·배치 검사, 소스 검사 연결, 검사기 자체의 정상·위반·누락 예제, 변경 후 Gradle 재실행, 설명·실행 근거 갱신.
- **#20~21:** 실제 제품 이름·폴더 정리와 ARCH-03/04/05 운영 활성화. 지금 제품 클래스를 옮기거나 운영 ARCH-05를 켜지 않는다.
- application·infrastructure·HTTP·config는 app-api에 둔다. domain-*는 기술에 독립적인 Kotlin 코어로 유지한다. 도메인 포트 선언, 불변 값 객체, 가변 주문장·실행기의 현재 책임을 보존한다.
- UseCase 인터페이스·Impl 쌍, 역할 전용 어노테이션, 새 프레임워크를 의무화하지 않는다. 기존 명시적 config Bean 조립을 유지한다.
- ARCH-01/03/04/06의 역할 등록 체계 전체를 교체하는 작업은 제외한다. ARCH-05가 그 전체 등록표를 필수 입력으로 삼아 새 클래스 등록 부담을 되살려서도 안 된다. 후속 운영 연결에서 같은 대상의 서로 다른 규칙이 모순되는지는 별도로 대조한다.
- FreezingArchRule 도입, 전체 코딩 스타일·함수/변수명 검사, 거래·DB·동시성 검증은 추가하지 않는다.

## 무엇을 관리하고 언제 수정하는가

| 변화 | 개발자가 바꿀 것 |
| --- | --- |
| 기존 역할·폴더에 새 클래스 추가 | 제품 코드와 필요한 기능 테스트. ARCH-05 등록표·fixture는 수정하지 않음 |
| data class DTO, 이름 있는 중첩 데이터 추가 | 공통 데이터 규칙에 해당하면 자동 검사. 별도 타입 등록 없음 |
| 새로운 정확한 폴더·소스 루트 도입 | ProjectLayoutPolicy의 경로·허용 역할·이유와 해당 정상/금지 경로 사례 |
| 새 종류의 협력자·저장 기술·구조 도입 | 공통 분류·명명 규칙과 검사기 사례 |
| 검사기가 놓친 결함 발견 | 재현용 fixture와 회귀 테스트. 실제 제품 클래스마다 예제를 복제하지 않음 |

정책은 Kotlin으로 관리한다. 폴더 정책은 기존 `ProjectLayoutPolicy.kt`, 분류·명명 조건은 제안 파일 `policy/NamingClassificationPolicy.kt`에 둔다. 위치를 여러 파일에 복사하지 않고 위치 ID를 참조한다. 범용 YAML/DSL이나 매 실행마다 기준 목록을 자동 생성하는 기능은 만들지 않는다.

**초기 개정에는 클래스별 이름 고정·역할 재정의·면제 목록이 없다.** 나중에 명확한 예외가 필요하면 특정 규칙·대상·이유·해소 조건을 별도 합의한다. 예외 기능을 미리 구현하거나 `SUPPORT`로 미분류 대상을 일괄 통과시키지 않는다.

## 허용 위치 정책

아래 경로는 소스 루트 `src/main/kotlin` 아래의 **정확한 부모 폴더**다. `A`는 `com/exchange/core/api`, `D`는 `com/exchange/core`를 뜻한다. 실제 정책에는 전체 경로를 쓴다. package는 경로의 `/`를 `.`으로 바꾼 값과 같아야 한다.

| 모듈·위치 ID | 허용 폴더 | 허용 분류 |
| --- | --- | --- |
| app-api · bootstrap | `D` | Boot 앱 시작점, 그 파일의 확인된 함수 운반 타입·생성 보조 타입 |
| app-api · config | `A/config` | 명시적 설정 조립 |
| app-api · http-errors | `A/common` | HTTP 예외 처리기, ErrorResponse 데이터, 확인된 생성 보조 타입 |
| app-api · order-http | `A/order/api` | Controller, Request/Response 데이터·enum, HTTP 변환 함수 운반 타입 |
| app-api · order-application | `A/order/application` | UseCase, Service, 내부 작업 데이터·enum, 확인된 생성 보조 타입 |
| app-api · order-persistence | `A/order/infrastructure/persistence` | order 저장 포트 구현, 영속 데이터·Entity·enum, 변환 함수 운반 타입 |
| app-api · ledger-persistence | `A/ledger/infrastructure/persistence` | ledger 저장 포트 구현, 영속 데이터·Entity·enum, 변환 함수 운반 타입 |
| app-api · matching-application | `A/matching/application` | Coordinator, 내부 작업 데이터·enum, 확인된 생성 보조 타입 |
| app-api · matching-ports | `A/matching/application/port` | Store 인터페이스, Publisher 인터페이스 |
| app-api · matching-persistence | `A/matching/infrastructure/persistence` | matching 저장 구현, Spring Data Repository, 영속 데이터·Entity·enum, Persistent Publisher 구현, 변환 함수 운반 타입 |
| app-api · matching-publish | `A/matching/infrastructure/publish` | NoOp Publisher 구현 |
| app-api · trading-ports | `A/trading/application/port` | 주문 조회 저장 계약, 원장 발행 계약과 DTO |
| app-api · trading-kafka | `A/trading/infrastructure/kafka` | Kafka 원장 발행 구현, 소유권과 확정 위치 관리 |
| domain-common · domain-common | `D/common` | 일반 코어·데이터·함수 운반 타입 |
| domain-fee · domain-fee | `D/fee` | 일반 코어·데이터·함수 운반 타입, Calculator·Resolver |
| domain-order · domain-order | `D/order` | 일반 코어·데이터·함수 운반 타입, Calculator·Resolver·Store 인터페이스 |
| domain-ledger · domain-ledger | `D/ledger` | 일반 코어·데이터·함수 운반 타입, Store 인터페이스 |
| domain-matching · domain-matching | `D/matching` | 일반 코어·데이터·함수 운반 타입. 엔진·주문장·실행기 포함 |

운영 코드에서 `org.apache.kafka` 타입은 trading-kafka에서만 사용할 수 있다. 다른 영역에서 이 어댑터의 타입을 직접 참조할 수 있는 곳은 설정 조립을 맡는 config뿐이다.

새 폴더와 하위 경로는 자동 허용하지 않는다. Java main 루트는 기존처럼 비어 있을 때만 비활성으로 취급한다. 실제 Java·생성 소스를 추가할 때는 정확한 루트·폴더와 필요한 생산 작업을 정책에 추가한다.

같은 역할·package에 두 소스 루트를 명시적으로 허용한다면 어느 루트를 쓰는지는 정책의 허용 범위다. 이전의 타입별 단일 루트 고정은 제거한다. 역할마다 루트를 제한할 필요가 있으면 폴더 정책으로 표현하며 개별 타입 목록으로 되돌리지 않는다.

**기존 정책에서 달라지는 부분:** bootstrap/common의 개별 클래스 이름 제한을 구조·이름 규칙으로 대체한다. application의 정상 내부 데이터도 자동 처리할 수 있게 해당 위치에 데이터 분류를 허용한다. 임의 Helper·Manager나 최상위 업무 함수를 application에 숨기는 포괄적 지원 역할은 허용하지 않는다.

## 분류와 이름을 판단하는 규칙

**대상 선정과 위치 검사를 분리한다.** 예를 들어 `CancelOrderUseCase`가 infrastructure에 있어도 먼저 UseCase 후보로 발견하고 잘못된 위치를 보고한다. 정답 폴더 안의 클래스만 찾으면 위치 위반을 놓치므로 금지한다.

아래 `…`에는 빈 문자열이 아닌 이름 부분이 필요하다. 자동 검사는 그 단어가 업무상 적절한 동사·대상인지는 판단하지 않는다. 이 표의 역할은 분류 결과이며 사람이 클래스마다 입력하는 값이 아니다.

| 분류 단서 | 추가 검사 | 허용 위치 |
| --- | --- | --- |
| 이름이 `…UseCase`, `…Service`, `…Coordinator` | 구체 클래스 또는 Kotlin object. `UseCase` 인터페이스는 같은 모듈·패키지의 구체 `UseCaseImpl`이 직접 구현할 때 허용한다. HTTP는 이 경우 계약 타입을 사용한다. 접미사만으로 된 이름은 위반이다. | 각각 order-application / order-application / matching-application |
| 이름이 `…Calculator`, `…Resolver` | 이름 부분이 비지 않았는지 확인. 클래스·object·인터페이스 형태 허용 | 해당 domain-fee 또는 domain-order의 정확한 위치 |
| 인터페이스이며 이름이 `…Store` | Spring Data 상속 신호가 함께 있으면 Store와 Repository 충돌 | domain-order, domain-ledger 또는 matching-ports |
| 비인터페이스가 `…Store` 이름을 쓰거나, 내부 Store 포트를 구현 | 구현 포트가 확인돼야 함. `Postgres` 또는 `Jpa` + 비어 있지 않은 대상 + `Store` | 포트 소속 영역의 persistence 위치 |
| Spring Data `org.springframework.data.repository.Repository` 상속 계층이거나 `…Repository` 이름 | 인터페이스이며 실제 Spring Data 상속이어야 함. 이름은 `…Repository` | matching-persistence |
| 인터페이스이며 이름이 `…Publisher` | 발행 포트 형태 | matching-ports 또는 trading-ports |
| 비인터페이스가 `…Publisher` 이름을 쓰거나 내부 Publisher 포트를 구현 | matching 포트의 `Persistent…Publisher`와 `NoOp…Publisher`, trading 포트의 `Kafka…Publisher` 확인 | 각각 matching-persistence, matching-publish, trading-kafka |
| `@Controller`·`@RestController` 또는 `…Controller` 이름 | 컨트롤러 어노테이션과 `…Controller` 이름 모두 필요 | order-http |
| `@Configuration` 또는 `…Config` 이름 | Configuration과 `…Config` 이름 모두 필요. Boot 시작점은 아래 별도 분류 | config |
| `@SpringBootApplication` | 비어 있지 않은 이름 + `Application`. Boot의 Configuration 메타 어노테이션은 중복 역할로 세지 않음 | bootstrap |
| `@ControllerAdvice`·`@RestControllerAdvice` | 이름은 `…ExceptionHandler`. 일반 Controller 어노테이션과는 별도 분류 | http-errors |
| JPA `@Entity` | 이름은 `…Entity`, 일반 DTO보다 구체적인 영속 데이터 분류 | 해당 persistence 위치 |
| Kotlin data/value class, Java record, enum | 아래 데이터 규칙 적용. 예약 업무 접미사·기술 역할 신호가 있으면 데이터로 우회시키지 않음 | 아래 위치별 기준 |
| 위 역할 신호가 없는 domain-*의 일반 선언 | 일반 코어로 분류하고 해당 모듈의 정확한 도메인 폴더를 검사 | domain-* 각자의 경로 |

- **이름과 구조는 같이 본다.** `@Service`·`@Component`만으로 역할을 승인하거나 위치를 면제하지 않는다. `@Service CancelOrderUseCase`는 이름 기반 UseCase, `@Service OrderManager`는 다른 단서가 없으면 미분류다. 검사용 어노테이션을 새로 붙일 필요가 없다.
- **포트 위치 오류도 별도로 잡는다.** 구현한 포트의 후보 역할은 이름·선언 형태로 먼저 식별한다. 포트가 잘못된 폴더에 있어도 구현 관계를 없던 것으로 만들지 않고 포트 자신의 배치 위반을 보고한다.
- **데이터가 업무 역할을 숨기지 않는다.** `data class FooUseCase`는 정상 DATA가 아니라 UseCase의 선언 형태 위반이다. `@Entity FooService`나 `@RestController FooUseCase`는 서로 다른 역할 신호가 충돌한다.
- **Store 구현의 소속:** domain-ledger 포트 → ledger-persistence, domain-order 포트 → order-persistence, matching-ports 포트 → matching-persistence로 연결한다. 구체 포트 이름별 목록은 만들지 않는다. 같은 영역의 여러 포트를 구현하면 한 역할로 합치고, 서로 다른 영역의 포트를 구현하면 충돌로 보고한다. 클래스 이름만으로 Balance가 ledger라는 의미를 추측하지 않는다.
- **Repository와 port 구현 판별:** 실제 import한 인터페이스·상위 타입 관계를 사용한다. 필요한 계층 정보가 없어 판별할 수 없으면 준비 오류다. 외부 라이브러리 전체를 검사 대상으로 넣거나 제품 객체를 생성하지 않는다. 고정된 외부 API 이름은 기술 규칙이며 프로젝트 클래스 전수 등록이 아니다.
- **공통 기술 어노테이션:** 위에 명시한 FQN과 프로젝트 내부에서 실제 읽은 합성 어노테이션의 메타 관계를 지원한다. 순환은 방문 집합으로 차단한다. 필요한 메타 정보가 없으면 추측하지 않고 준비 오류다. 임의 외부 합성 어노테이션 지원을 검증 없이 주장하지 않는다.

### 데이터·중첩·함수·일반 코어

| 대상 | 자동 처리와 경계 |
| --- | --- |
| order-http의 데이터 | data/value class 또는 record는 `…Request`·`…Response` 형식, enum은 접미사 강제 없음. 이름만 Request인 일반 업무 클래스는 데이터로 자동 승인하지 않음 |
| http-errors의 데이터 | 같은 데이터 형태이면서 `…ErrorResponse`. 특정 ApiErrorResponse 이름을 등록하지 않음 |
| application 내부 데이터 | data/value class, record, enum은 정확한 부모 위치에서 허용. `Result` 등 이름에 새 Dto 접미사를 강제하지 않음. 일반 Helper는 이 분류에 해당하지 않음 |
| persistence 데이터 | Entity는 별도 규칙, 나머지 data/value class, record, enum은 해당 정확한 persistence 위치에서 허용. Payload 등의 기존 이름 유지 |
| domain-* 일반 코어 | 값 객체·sealed 인터페이스·예외·엔진·가변 주문장·실행기 등을 포괄. 임의 Domain 접미사를 강제하지 않음. 예약 역할 신호가 있으면 일반 코어로 떨어뜨리지 않음 |
| 이름 있는 중첩 타입 | 독립적으로 분류하고 실제 module/package와 원본 경로를 검사. UseCase 안의 data class Result는 별도 등록 없이 DATA가 됨. 중첩된 업무 타입도 숨기지 않음 |
| companion·익명·lambda | 실제 Kotlin 메타데이터와 enclosing 관계로 소유자를 확인한 경우에만 이름 검사에서 소유자에 귀속. 소유자 누락·손상은 준비 오류 |
| 최상위 함수 운반 타입 | 실제 Kotlin 파일 facade/part 메타데이터와 원본 연결로 식별. `@file:JvmName`도 이름 등록 없이 처리. domain, order-http, persistence의 명시한 함수 위치 또는 Boot 시작점 원본에서만 허용 |
| 다중 파일 facade | metadata의 part 연결과 모든 part의 원본·모듈·위치를 확인해야 함. 소유 관계가 불명확하면 준비 오류. 하나의 임의 SourceFile을 골라 통과시키지 않음 |
| 클래스가 없는 typealias·package 파일 | 타입 분류를 억지로 만들지 않고 원본 폴더·루트 규칙을 적용 |

`SUPPORT`는 미분류 대상을 담는 기본값으로 사용하지 않는다. `Kt`·`$`·`Helper`라는 이름만으로 생성/지원 타입이라 판단하지 않는다. 도메인 기본 코어 분류는 명시한 도메인 모듈에만 적용하고 app-api에는 적용하지 않는다.

데이터 형태나 일반 코어로 분류됐다고 그 안에 비즈니스 로직·금지 의존이 없다는 뜻은 아니다. 역할의 실제 의미는 리뷰, 관련 의존 제한은 기존 ARCH 규칙의 책임이다. Kotlin 메타데이터로 data/value/facade 정보를 읽는 기술은 구현 단계에서 현재 컴파일러 예제로 확인한다.

## 입력 → 분류 → 판단 → 보고

1. **입력:** 기존 모듈별 전체 클래스·main 원본 목록과 루트·폴더·공통 분류 정책을 받는다. 클래스별 NamingBinding 목록은 받지 않는다. 정상 접미사·정답 폴더로 수집 대상을 제한하지 않는다.
2. **준비:** 모듈/파일 누락·중복·손상·구문 오류, 필요한 상속/메타 정보, 빈 클래스 또는 빈 업무 대상, 잘못된 정책을 확인한다. 정책의 중복 ID·알 수 없는 위치/역할·루트·빈 기술 목록은 준비 오류다.
3. **원본 연결과 생성 타입 처리:** 모듈·package·SourceFile 및 확인된 Kotlin 생성 관계로 원본을 연결한다. 준비 오류이면 최종 준수 판정으로 넘어가지 않는다. 클래스 없는 원본도 소스 검사에서 보존한다.
4. **전체 분류:** 각 일반 타입에 적용되는 모든 역할 단서를 모은다. 같은 역할의 여러 근거는 합친다. 기술 전용 분류는 데이터 기본 분류보다 구체적이다. 서로 다른 업무·기술 역할이 동시에 성립하면 충돌이다. 데이터·일반 코어는 업무·기술 역할 단서가 없는 경우에만 적용한다. 정책 목록에서 먼저 나온 한 개를 선택하지 않는다.
5. **규칙 비교:** 역할별 이름·선언 형태·허용 module/package를 비교한다. 별도로 실제 root·폴더·package 일치를 검사한다. 허용 위치 중 하나를 실제 위치와 비교하되, 클래스마다 하나의 기대 위치를 미리 기록하지 않는다. 정책에 없는 다른 루트는 같은 package라도 실패한다.
6. **결과:** 준비 오류는 미평가로 중단한다. 입력이 온전하면 미분류/충돌을 포함한 모든 위반을 모아 실패하고, 위반이 없으면 통과한다. 각 대상의 적용 규칙·분류 근거·위치와 생성 타입 소유자를 보고한다.

검사 대상 제품의 메서드·DB·외부 API를 실행하거나 소스·정책을 자동 수정하지 않는다. 준비가 온전한 경우 한 타입의 위반 때문에 다른 타입의 진단을 숨기지는 않는다.

### 결과 계약과 기존 구현에서 달라지는 오류

| 상황 | 결과 |
| --- | --- |
| 정상 타입이 새로 추가됨 | 자동 분류·검사, 별도 등록 없이 통과 |
| app-api의 FooManager처럼 어떤 규칙에도 해당하지 않음 | `evaluated=true`, ARCH-05 `unclassified` 위반. 발견·진단 대상에 포함 |
| Controller와 UseCase 등 상충하는 역할 단서 | `evaluated=true`, `roleConflict` 위반과 충돌 규칙·근거. 임의 선택하지 않음 |
| 분류는 가능하나 이름·형태·위치가 틀림 | `name`, `roleShape`, `module`, `package` 등 위반. 가능한 서로 다른 항목을 함께 보고 |
| 읽기·구문·메타 정보·모듈 입력 누락 또는 정책 자체 오류 | `evaluated=false`. 준수 위반/평가 목록은 비우고 준비 오류만 보고 |

이전의 “미등록 타입이면 준비 오류”는 제거한다. 미분류는 **입력을 못 읽은 상태가 아니라, 읽은 코드가 공통 분류 규칙을 만족하지 않은 상태**다. 정책 설정 자체가 중복/모순인 경우와 실제 타입이 서로 다른 역할 신호를 가진 경우도 구분한다.

보고에는 ARCH-05, 대상 FQN/파일, 적용 규칙 ID·분류 근거, 실제값·허용값, 항목을 남긴다. 행 번호가 없으면 만들지 않는다. 파일당 폴더 위반은 중복 타입 수만큼 반복하지 않는다. 입력·정책 나열 순서가 달라도 결과는 같아야 한다. 준비 오류가 있으면 “위반 0”만으로 성공할 수 없다.

## 정상·위반·누락 수용 사례

아래 AUTO 번호는 **개정 명세의 사례 ID**다. 테스트 메서드 개수와 일대일 대응하지 않는다. 기대값은 아래 계약에서 정하며 구현의 분류 결과나 허용 목록을 복사해 정답으로 쓰지 않는다.

| 사례 | 입력 | 기대와 근거 |
| --- | --- | --- |
| AUTO-01 자동 추가 | 기존 정상 주문 application 예제에 AmendOrderUseCase 소스만 추가 | 정책·binding·fixture 등록을 수정하지 않고 통과. 평가 대상에 새 타입이 포함 |
| AUTO-02 이름 오류 | UseCase라는 이름만 있거나 application에 OrderManager 추가 | 각각 name / unclassified 위반. 알 수 없는 클래스가 검사를 빠져나가지 않음 |
| AUTO-03 잘못된 위치 | CancelOrderUseCase를 config 또는 persistence에 둠 | UseCase로 발견된 뒤 package 위반. 정답 경로 밖에서도 수집 |
| AUTO-04 역할 형태 | interface FooUseCase / data class FooService | roleShape 위반. DATA나 포트로 우회하지 않음 |
| AUTO-05 Service 어노테이션 | @Service CancelOrderUseCase / @Service OrderManager | 전자는 정상 위치면 UseCase로 통과, 후자는 미분류. @Service 자체는 허가가 아님 |
| AUTO-06 기술 역할 이름 | @RestController OrderEndpoint / @Configuration Wiring | 각각 Controller/Config 이름 위반. @RestController FooUseCase는 roleConflict |
| AUTO-07 업무 데이터 | UseCase.Result data class, 새 HTTP data class AmendOrderRequest | 별도 등록 없이 통과. Result에 UseCase 접미사 강제 안 함 |
| AUTO-08 데이터 위장 | 일반 class FooRequest / data class FooUseCase / @Entity FooService | 각각 미분류 / 역할 형태 위반 / 역할 충돌 |
| AUTO-09 일반 코어 | domain-ledger의 새 BalancePolicy와 기존 엔진·sealed·value 타입 | 해당 모듈의 정확한 도메인 위치면 통과. UseCase 신호를 가진 코어 타입은 일반 코어로 면제 안 함 |
| AUTO-10 계산과 선택 | fee/order의 정상 FooCalculator·FooResolver | 형식·배치 검사 통과. 의미를 바꾼 이름 교체까지 검출한다고 기대하지 않음 |
| AUTO-11 Store 구분 | Ledger의 BalanceStore 인터페이스와 이를 구현한 PostgresBalanceStore | 포트와 구현 자동 분류. 구현의 위치는 ledger-persistence |
| AUTO-12 저장 반례 | FakeBalanceStore: BalanceStore / PostgresBalanceStore가 포트 구현 안 함 / ledger 구현을 order 위치에 둠 | name / roleShape / package 위반 |
| AUTO-13 포트 복수·누락 | 같은 영역의 두 Store 구현 / order·ledger 두 영역 Store 구현 / 필요한 상위 정의 읽기 실패 | 한 역할로 통과 / roleConflict / 준비 오류 |
| AUTO-14 Repository | JpaRepository 상속 FooRepository / 동일 상속 FooStore / 상속 없는 FooRepository | 통과 / Store·Repository 역할 충돌 / roleShape 위반 |
| AUTO-15 Publisher | 포트를 구현한 Persistent…Publisher, NoOp…Publisher, Kafka…Publisher의 이름·위치·포트 영역 | 지정된 포트 영역과 구현 위치가 모두 맞으면 통과. 새 접두사 자동 허용 안 함 |
| AUTO-16 시작점·오류·Entity | Boot 시작점, Advice 처리기, ErrorResponse, JPA Entity | 공통 구조·이름 규칙으로 통과. 특정 클래스 FQN 등록 없이 처리 |
| AUTO-17 생성 타입 | companion·익명·lambda, 정상 JvmName facade, 다중 파일 facade/parts | 실제 관계 확인 시 자동 처리. 소유·part 누락은 준비 오류 |
| AUTO-18 이름 위장 | ForgedKt·Forged$Helper 일반 클래스가 app-api에 있음 | metadata 근거 없으면 생성 타입으로 제외하지 않고 미분류 |
| AUTO-19 경로 허용 | 정상 package라도 미등록 하위 폴더·새 root에 원본을 둠 | allowedFolder / sourceRoot 위반. 전체 소스 수집은 허용 목록과 독립 |
| AUTO-20 실제 폴더 | package는 유지하고 파일만 다른 폴더로 이동 | sourceFolder 위반. .class 경로가 맞아도 실패 |
| AUTO-21 원본 경계 | 주석 속 package, classless 파일, 복수 선언, Java 파일, 구문 오류 | 실제 구문·폴더 검사 유지. 구문 오류는 준비 오류, 여러 타입은 파일 위반 중복 없음 |
| AUTO-22 수집 경계 | 빈 업무 대상, 삭제·손상, 복수 모듈, 모호한 원본, 메타 파싱 실패 | 준비 오류와 evaluated=false. 빈 결과를 통과시키지 않음 |
| AUTO-23 정책 경계 | 없는 역할·위치, 중복 경로/규칙 ID, 서로 다른 업무 신호 충돌 | 설정 오류는 준비 오류. 온전한 정책에서 타입의 충돌은 roleConflict |
| AUTO-24 순서 독립 | 같은 타입·정책 입력 순서를 뒤집음 | 분류·위반·준비 오류가 동일. 첫 매칭 우선 통과 없음 |
| AUTO-25 실제 추가 흐름 | Gradle TestKit에서 main 클래스를 한 파일 추가하고 다시 실행 | Test 작업 재실행, 새 타입이 실제 import→분류→판정→보고에 포함. 정상은 통과, Manager 반례는 검사 실패 |
| AUTO-26 정책 재실행 | 허용 폴더·명명/분류 정책만 수정 | 검사 재실행, 변경한 정확한 범위만 결과에 반영. 기존 UP_TO_DATE 재사용으로 숨기지 않음 |
| AUTO-27 이름/폴더 동시 변경 | Calculator를 Resolver로 바꾸고 다른 허용 fee/order 모듈·package로 일관되게 이동 | 공통 형식·위치가 맞으면 ARCH-05는 통과 가능. 의미적 소속은 리뷰라는 합의의 한계 확인 |
| AUTO-28 실제 적용 경계 | 개정 검사기 예제 전체와 현재 운영 ARCH 테스트 실행 | 예제·기존 운영 규칙 회귀 확인. 운영 ARCH-05 활성화 완료라고 보고하지 않음 |

특히 AUTO-25는 클래스 목록을 테스트 코드에서 importClasses로 수동 열거하는 것만으로 대신할 수 없다. 소스 추가만으로 새 클래스를 발견하는 경로를 실제 컴파일·수집과 연결한다. 고의 위반을 정확하게 검출하면 검사기 테스트는 성공한다.

이전 NAME-01~28 중 소스·폴더·입력 무결성 계약은 유지한다. “타입 미등록·exactName·타입별 location이 필요하다”는 기대값은 위 AUTO 계약으로 교체한다. 기존 테스트를 삭제해 숫자만 맞추거나, 빈 bindings를 자동 허용하는 수정으로 끝내지 않는다.

## 책임 분할과 구현 순서

파일명은 제안이며 계약을 지키는 한 내부 분할은 조정할 수 있다.

| 책임 | 재사용·변경 대상 |
| --- | --- |
| 전체 발견·입력 무결성 | ModuleRegistration, ProductionScopeImporter, MainSourceSnapshot 재사용 |
| 분류·이름 조건 | 제안 NamingClassificationPolicy.kt. 구조 신호·이름 형식·허용 위치 ID·충돌 판단을 명시 |
| 자동 분류 결과 | NamingPlacementScope.kt. 외부 NamingBinding 제거, 내부 계산 결과에 role/rule/evidence/owner 기록 |
| 이름·위치 비교 | RoleNamingPlacement.kt. 정확한 클래스 이름 대신 공통 이름·형태·배치 규칙 |
| 파일·소스 검사 | SourcePlacement, SourcePackageParser 재사용. metadata 원본 연결이 필요한 부분만 보완 |
| 최종 보고 | NamingPlacement.kt. 준비 오류와 실제 분류 위반 구분, 전체 대상 처리 증거 |
| Gradle 입력 | main-sources.gradle.kts, build.gradle.kts. 정책 입력 추적과 TestKit 연결 유지 |

1. **첫 작은 단위:** AUTO-01/02/03/24. 한 정책으로 새 UseCase 자동 포함, 미분류 실패, 잘못된 위치 탐지, 순서 독립을 TDD로 만든다. 기존 등록 기반 코드는 이 기대를 충족하지 못함을 확인한다.
2. **역할·데이터 경계:** AUTO-04~16. 업무 접미사·기술 증거·DTO·일반 코어가 서로를 면제하지 않게 검증한다. test-reviewer 관점으로 기대값을 점검한 후 구현한다.
3. **생성·원본 연결:** AUTO-17~23. 현재 Kotlin의 data/value/facade/companion 메타데이터와 Java record, 합성 어노테이션·Repository 계층이 실제로 읽히는지 컴파일 예제로 확인한다. 기술적으로 불가능하거나 과도한 추가 범위가 드러나면 해당 보장만 논의한다. 그 사실을 자동 제외로 숨기지 않는다.
4. **실제 추가·회귀:** AUTO-25~28. Gradle에서 소스만 추가해 재실행·포함을 확인하고 기존 구조 검사를 실행한다. 제품 코드 이동 없이 개정 명세·흐름·실행 근거를 맞춘다.

검증 명령(최종 결과는 구현 리뷰와 실행 근거에서 구분):

```sh
./gradlew :architecture-tests:test --tests '*NamingPlacement*Test' --tests '*SourcePlacement*Test' --no-daemon --console=plain
./gradlew :architecture-tests:test --no-daemon --console=plain
./gradlew build --no-daemon --continue --stacktrace --rerun-tasks
```

보고서는 `architecture-tests/build/reports/tests/test/`와 `architecture-tests/build/test-results/test/`다. 구조 검사에는 DB·서버·Docker를 요구하지 않는다. 전체 build의 기존 제품 통합 테스트는 Docker가 필요하다. 이전 로컬 IPv6 우회 환경은 새 실행의 필수 조건으로 고정하지 않고 환경 문제가 재현될 때만 별도로 기록한다.

## 완료 기준·후속·남은 확인

- [x] 일반 제품 클래스·DTO·중첩 데이터·확인된 Kotlin 운반 타입에 수동 NamingBinding을 요구하지 않는다.
- [x] 정책을 바꾸지 않은 채 새 정상 클래스 소스만 추가하면 실제 컴파일·수집·검사가 자동으로 포함한다.
- [x] 미분류·충돌·형태·이름·위치 위반과 읽기/정책 준비 오류를 구분한다. 모든 발견 대상에 처리 근거가 남는다.
- [x] 원본 폴더·package, 정확한 허용 경로, 생성 source root, Gradle 변경 추적의 기존 보장을 유지한다.
- [x] 포괄적인 SUPPORT/무시 목록, 모든 클래스 역할 어노테이션, bindings 자동 생성으로 관리 부담을 옮기지 않는다.
- [x] 개정 수용 사례·기존 구조 검사·필요한 전체 회귀의 실제 명령/커밋/결과를 기록한다. 기존 525개 결과를 새 완료 증거로 제시하지 않는다.
- [x] HTML·PR에서 개정 구현과 이전 기록, 자동 보장과 의미 리뷰, #19 예제와 #20~21 운영 적용을 구분한다.

**차단하는 사용자 미결정은 없다.** 역할별 공통 형식·위치 자동 검사와 업무 의미 리뷰의 경계는 사용자가 선택했다. 자동 분류 세부 정책은 위 계약대로 구현했다. 새로운 허용 역할·위치나 실질적 보장 변경이 필요해지면 그때 논의한다. 전체 build에서 ARCH-05 71개·다른 구조 검사 237개·제품 243개가 실패·오류·skip 없이 통과했다. 명령과 실행한 코드의 해시는 [실행 근거](architecture-05-verification.json), 사례와 흐름은 [구현 리뷰](architecture-05-review.md)에 연결했다.

#20~21에서는 실제 이름·폴더 정리와 기존 의존 검사 입력 연결을 진행한다. 아직 이동하지 않은 레거시 예외가 필요한 경우 구체 위반·이유·후속 티켓으로 한정하며 모든 클래스의 일상적 등록표로 사용하지 않는다. 기존 ARCH-03/04 등록 방식의 전면 자동화는 별도 범위다. PR #32나 이 문서만으로 #19 전체를 닫지 않는다.

**설계 근거:** [ArchUnit 공식 가이드](https://www.archunit.org/userguide/html/000_Index.html#_getting_started)는 전체 수집과 조건 기반 규칙을 구분한다. [우아한형제들 기술블로그](https://techblog.woowahan.com/26835/)의 기존 위반 동결은 클래스별 역할 등록과 다른 개념이다. 이번 개정은 그 동결 기능을 도입하는 작업이 아니다.

<!-- ARCH04_HISTORY_START -->

# 구조 검사 명세 — #19 · ARCH-04 애플리케이션 구현 독립

대상: [#19 공통 구조 검사 기반 구현 및 명세 v1 적용](https://github.com/0Chord/coin-exchange/issues/19). 기준: [PR #30](https://github.com/0Chord/coin-exchange/pull/30)이 병합된 `feature/phase-2/integration`의 **`07d4e0501dc5de7bbc9f6709eaa04ae22eb7741c`**. 확인일: 2026-09-27.

**상태: 합의한 ARCH-04 로컬 구현·검증 완료.** 신규 ARCH-04 41개를 포함한 구조 검사 **237개**, 기존 제품 테스트 **243개**가 전체 빌드에서 재실행되어 실패·오류·skip 없이 통과했다. 구현은 검사기와 테스트 예제에 한정하며 운영 적용은 #20–21이다. [구현 흐름·실제 코드](architecture-04-review.md), [실행 근거와 소스 해시](architecture-04-verification.json)를 연결한다. 병합된 ARCH-03 이하 기록은 뒤에 보존한다.

## ARCH-04 · 먼저 읽을 핵심

**업무를 조율하는 코드가 특정 DB 구현이나 HTTP 표현에 묶이지 않도록 검사한다.** 여기서 애플리케이션은 외부 진입점인 유즈케이스와 내부 예약·정산 Service, 실행을 연결하는 Coordinator를 포함한다.

| 관계 예시 | 기대 결과 | 이유 |
| --- | --- | --- |
| 유즈케이스 → 내부 작업 → `BalanceStore` 포트 | 허용 | 업무 조율과 저장 요청은 애플리케이션 책임 |
| 내부 작업 → 도메인 계산기·상태 전이 메서드 | 허용 | 판단은 도메인에 요청함 |
| 유즈케이스·내부 작업 → `PostgresBalanceStore` | 위반 | 업무 코드가 구체 저장 구현에 묶임 |
| 유즈케이스 → HTTP 요청 DTO·컨트롤러·응답 매퍼 | 위반 | 업무 계층이 HTTP 표현에 의존함 |
| `config` → 저장 구현 생성 → 포트로 유즈케이스에 연결 | 조립 관계는 허용 | 구현 선택과 객체 연결은 config 책임 |
| 유즈케이스 → `config`의 Bean 생성 메서드 | 위반 | 조립 객체를 업무 코드에서 사용하는 우회 |
| 역할 목록·검사할 파일이 빠짐 | 준비 실패·미평가 | 불완전한 검사를 통과로 표시하지 않음 |

**이번 결과도 검사기의 예제 검증이다.** #19에서는 정상·위반·누락 입력에 대한 판정을 만들고, 실제 운영 클래스의 이동·적용은 #20–21에서 한다. 제품 코드를 바꾸거나 #19 전체를 종료하는 작업이 아니다.

## 허용·금지와 검사 범위

**검사 출발점은 유즈케이스와 모든 등록된 애플리케이션 협력자다.** 유즈케이스만 검사하고 내부 Service를 빠뜨리지 않는다. 이름이나 `@Service`만 보고 검사기의 허용 역할로 자동 분류하지 않는다. 이것은 Bean 등록 방식을 바꾸는 제안이 아니다. 현재처럼 config의 `@Bean`에서 구체 구현을 조립·주입한다. 현재 Service 이름인 진입점도 역할에 따라 같은 기준을 받으며 이름·폴더 적합성은 ARCH-05가 맡는다.

| 출발 역할 | 허용하는 프로젝트 내부 대상 | 금지하는 프로젝트 내부 대상 |
| --- | --- | --- |
| 유즈케이스·내부 Service·Coordinator·애플리케이션 보조 코드 | 등록한 도메인 값·명령·이벤트·예외·계산/상태 객체, 저장·발행 포트, 다른 애플리케이션 협력자, 명시한 실행기 진입 계약 | PostgreSQL/JPA 등 기술 구현, 영속 엔티티·Spring Data Repository, HTTP 컨트롤러·DTO·매퍼·예외 응답 처리기, config 조립 객체 |
| 명시한 config 조립 객체 | 필요한 애플리케이션·도메인·포트·구체 구현·외부 조립 타입 | 이 규칙의 업무 의존 판정 출발점에서는 제외. 역할·누락 검증에서는 제외하지 않음 |
| 저장 구현·HTTP 코드·도메인·포트 선언·실행기 내부 | ARCH-04의 출발점이 아님 | 각 계층의 다른 규칙과 동작 검증에서 다룸 |

**포트를 통해 구체 구현이 실행된다는 이유로 호출자를 금지하지 않는다.** `유즈케이스 → BalanceStore`는 허용이고, 런타임에 주입된 PostgreSQL 구현의 DB 작업은 그 구현의 책임이다. 대신 `유즈케이스 → 내부 Service → PostgresBalanceStore`라면 내부 Service도 검사 출발점이므로 그 위치에서 위반을 보고한다.

**직접 참조 범위:** 호출·생성·메서드/생성자 참조뿐 아니라 주입·필드·인자·반환·배열·제네릭·상속·어노테이션에 관측되는 금지 타입도 검사한다. 사용하지 않는 구체 저장소 필드도 위반이다. 애플리케이션이 도메인 규칙을 직접 재구현했는지, 다른 유즈케이스 호출이 적절한지, 엔진·주문장 변경의 소유권이 맞는지는 이 타입 검사만으로 판정하지 않는다.

## config 조립 예외의 경계

`LedgerPersistenceConfig`가 `PostgresBalanceStore`를 생성하고 `BalanceStore`로 서비스에 전달하는 현재 구조를 보존한다. 업무 코드가 config를 참조하는 방향까지 허용하는 예외가 아니다.

1. **예외는 등록한 구체 타입에만 적용한다.** `config`라는 이름·폴더나 `@Configuration` 하나만으로 검사 대상에서 지우지 않는다. 설정 패키지에서 발견한 타입·설정 어노테이션이 붙은 타입을 역할 목록과 대조한다.
2. **업무 역할과 config 역할을 동시에 부여하면 준비 오류다.** 애플리케이션 타입에 `@Configuration`을 붙였다는 이유로 조용히 검사 제외하지 않는다. 실제 중첩 타입도 업무 역할과 조립 역할이 겹치면 충돌이다.
3. **애플리케이션에서 config를 참조하면 위반이다.** 주입·필드·정적 함수·Bean 메서드·메서드 참조 등 관측되는 방향에 동일 적용한다. `ApplicationContext.getBean` 같은 서비스 검색으로 구현 선택을 끌어오는 방식도 아래 명시 기술 정책으로 막는다.
4. **조립 허용이 config 내부의 모든 동작을 인증하지 않는다.** 타입 검사로 “이 메서드는 객체 연결만 하고 거래 업무를 실행하지 않는다”를 증명할 수 없다. config에 업무 판단·상태 변경을 넣지 않았는지 의미 리뷰로 확인한다. config에 다른 규칙의 위반이 있어도 ARCH-04 예외로 면제하지 않는다.

## 입력 → 판단 → 통과·실패 보고

| 단계 | 입력 → 판단 | 결과와 중단 조건 |
| --- | --- | --- |
| 1. 대상 준비 | 실제 출력 전체·발견 패키지·필수 타입·역할 목록 → 누락/손상/중복/역할 충돌 대조 | 오류가 있으면 `ARCH-04 미평가`. 부분 위반 목록과 검사 참조 수는 비우고 중단 |
| 2. 출발점 선택 | 준비된 역할 → 유즈케이스·협력 작업·그 보조/생성 코드 선택 | config는 조립 역할 수로 따로 표시하며 업무 검사 출발점에는 넣지 않음 |
| 3. 방향 판단 | 각 출발점의 직접 참조 → 내부 역할 표와 명시 외부 기술 정책 비교 | 허용이면 다음 참조 확인. 금지면 출발·대상과 근거를 위반 목록에 추가 |
| 4. 보고 | 전체 판단 → 정렬·중복 제거, 실제 위치 연결 | 준비 오류 없음 + 위반 없음이면 **예제 범위 통과 / 운영 미적용**. 위반이 있으면 규칙·타입·파일·관측한 행 보고 |

통과 보고에는 검사한 애플리케이션 타입 수·직접 참조 수와 조립 역할 타입 수를 구분한다. config만 있어서 업무 검사 대상이 0개인 입력은 통과할 수 없다. 행 정보가 없으면 `null` 또는 위치 미상으로 남기며 config나 호출자의 행을 임의로 붙이지 않는다. 구조 위반을 발견하는 예제 테스트는 **그 위반이 기대와 맞게 검출됐을 때 테스트가 통과**한다.

검사는 컴파일 결과를 읽는 과정이다. Spring 컨텍스트·DB·서버·실제 거래 메서드를 실행하지 않으며 거래 상태, 트랜잭션, 콜백 실행 순서나 롤백을 바꾸지 않는다. 오류가 없는 애플리케이션 타입의 직접 참조만 검증한다는 뜻이지 모든 런타임 호출 조합을 추적한다는 뜻은 아니다.

<details markdown="1">
<summary>현재 코드 근거와 명시 외부 기술 정책</summary>

## 확인한 현재 코드와 보존할 계약

아래는 통합 `07d4e05`의 소스를 읽어 확인한 사실이다. 새 테스트 실행 결과가 아니다. 현재 업무 코드와 저장 구현이 같은 `app-api` 모듈·옛 패키지에 있으므로 모듈 이름이나 `com.exchange.core.api` 전체를 역할 판정에 사용할 수 없다.

| 실제 코드 | 확인한 책임과 ARCH-04 설계 근거 |
| --- | --- |
| [OrderSubmissionService](https://github.com/0Chord/coin-exchange/blob/07d4e05/app-api/src/main/kotlin/com/exchange/core/api/order/OrderSubmissionService.kt), [OrderCancellationService](https://github.com/0Chord/coin-exchange/blob/07d4e05/app-api/src/main/kotlin/com/exchange/core/api/order/OrderCancellationService.kt) | 진입점이 예약·정산/해제와 매칭 조율을 호출함. 각각 #20에서 SubmitOrderUseCase·CancelOrderUseCase로 이행할 대상 |
| [OrderFundingService](https://github.com/0Chord/coin-exchange/blob/07d4e05/app-api/src/main/kotlin/com/exchange/core/api/order/OrderFundingService.kt), [OrderReservationReleaseService](https://github.com/0Chord/coin-exchange/blob/07d4e05/app-api/src/main/kotlin/com/exchange/core/api/order/OrderReservationReleaseService.kt), [TradeSettlementService](https://github.com/0Chord/coin-exchange/blob/07d4e05/app-api/src/main/kotlin/com/exchange/core/api/order/TradeSettlementService.kt) | 도메인 계산/상태 전이와 BalanceStore·OrderReservationStore·LedgerTransactionStore를 사용하고 Spring `@Transactional`로 작업 경계를 지정함 |
| [MatchingApplicationService](https://github.com/0Chord/coin-exchange/blob/07d4e05/app-api/src/main/kotlin/com/exchange/core/api/matching/MatchingApplicationService.kt) | MarketCommandProcessor와 MatchingEventPublisher를 사용하고 Future 결과를 기다림. #20의 MatchingCoordinator 후보이며 실행기 내부 구현을 application으로 재분류하지 않음 |
| [LedgerPersistenceConfig](../app-api/src/main/kotlin/com/exchange/core/api/config/LedgerPersistenceConfig.kt), [MatchingPersistenceConfig](../app-api/src/main/kotlin/com/exchange/core/api/config/MatchingPersistenceConfig.kt) | PostgreSQL/JPA 구현과 포트·업무 객체를 연결함. config 조립 예외의 정상 사례 |
| [MatchingConfig](../app-api/src/main/kotlin/com/exchange/core/api/config/MatchingConfig.kt) | 실행기 구현, NoOp 발행 구현, 조율 서비스를 연결함. 구현 이름에 Store가 없거나 저장 동작이 없어도 조립 역할로 판단 |
| [PersistentMatchingEventPublisher](https://github.com/0Chord/coin-exchange/blob/07d4e05/app-api/src/main/kotlin/com/exchange/core/api/matching/persistence/PersistentMatchingEventPublisher.kt) | 발행 포트 구현으로 저장 포트에 위임함. 애플리케이션에서 포트 대신 이 구현을 직접 사용하는 것은 금지 대상 |

`MatchingEventPublisher`는 현재 `matching.publish`, `MatchingEventStore`는 `matching.persistence`에 있지만 포트다. `NoOpMatchingEventPublisher`는 저장하지 않아도 구체 구현이다. 옛 위치·이름만으로 허용/금지를 뒤집지 않는다. 현재 역할 예시는 실제 코드 이행 때 전체 출력·역할 목록과 다시 대조하며, 표에 나온 파일만 운영 검사 대상으로 제한하지 않는다.

### 외부 기술의 세부 검사 정책

- **허용 유지:** JDK/Kotlin의 일반 자료·컬렉션·예외·시간/UUID, 현재 실행기 계약을 사용하는 Future/동시성 타입, Spring의 `@Transactional`과 관련 annotation/enum, DI·컴포넌트 메타데이터. Spring 전체 금지를 사용하지 않는다. 트랜잭션 어노테이션을 허용한다고 실제 프록시·롤백을 검증한 것은 아니다.
- **직접 DB 의존 금지:** `java.sql.`, `javax.sql.`, `org.springframework.jdbc.`, `jakarta.persistence.`, `javax.persistence.`, `org.springframework.data.repository.`, `org.springframework.data.jpa.repository.`, `org.hibernate.`, `org.postgresql.`. 별도 Spring Data 기술을 쓰면 구체 목적과 정상 반대 사례를 확인해 목록을 확장한다.
- **HTTP 표현·클라이언트 의존 금지:** `org.springframework.web.`, `org.springframework.http.`, `jakarta.servlet.`, `javax.servlet.`, `java.net.http.`. `ResponseEntity`, Spring 웹 요청 DTO/매핑, WebClient 등 웹 기술을 애플리케이션으로 끌어오지 않는다. `java.net.URI` 같은 일반 값 타입은 이 이름만으로 금지하지 않는다.
- **조립 우회 금지:** `org.springframework.beans.factory`의 `BeanFactory`·`ListableBeanFactory`·`HierarchicalBeanFactory`, 그 `.config` 패키지의 `AutowireCapableBeanFactory`·`ConfigurableBeanFactory`·`ConfigurableListableBeanFactory`, `org.springframework.context`의 `ApplicationContext`·`ConfigurableApplicationContext` 및 이 계약들의 하위 타입. `org.springframework.context.annotation.Bean`·`Configuration`의 직접 사용도 application에서는 금지한다. 이 분류에 필요한 컨테이너 상속 관계가 미해석이면 통과로 추정하지 않고 준비 오류로 보고한다. 일반 DI 어노테이션까지 일괄 금지하지 않는다.
- 프로젝트 내부 금지 역할은 외부 기술 목록과 무관하게 거절한다. 구현체를 인터페이스나 메서드 참조로 사용하거나 `UseCase`로 개명해도 구체 구현 역할이면 위반이다. 외부 타입을 내부 역할로 오등록해 정책을 우회하는 입력은 거절한다.

Spring 트랜잭션 지원·일반 언어 기능 허용은 기존 합의다. 위 구체 패키지·컨테이너 목록은 이번에 구현한 **상세 검사 정책**이다. 모든 외부 I/O·직렬화 라이브러리·리플렉션·서비스 검색 구현을 전수 금지하는 목록은 아니다. 현재 사용하지 않는 기술까지 광범위하게 모아 선행 도입하지 않는다.

</details>

<details markdown="1">
<summary>역할·누락 검증과 기존 검사 기반 재사용</summary>

## 역할 준비와 누락 방지

입력은 ① 읽을 컴파일 출력과 독립적인 발견 범위, ② 필수 타입 목록, ③ 구체 역할 목록으로 나눈다. 검사 결과를 복사한 목록으로 대상의 완전성을 증명하지 않는다.

- 역할은 애플리케이션 진입점/협력자/보조 코드, 도메인, 포트, 허용 실행기 진입 계약, HTTP, 기술 구현·영속 모델, config로 구분한다. 출발점 범위와 금지 목적지 범위를 함께 받는다. 새 이름으로 바꿔도 역할에 따른 판정은 유지한다.
- 예제에는 적어도 유즈케이스·협력자 각 하나, 포트와 config 정상 반대 사례가 있어야 한다. 검사 입력의 애플리케이션 출발점이 비면 미평가다. 작은 검사 호출마다 config·포트 인스턴스가 있어야 한다는 뜻은 아니며, 선언한 필수 타입 누락은 별도로 실패한다.
- 발견한 application/config 패키지 타입과 명시한 필수 타입을 역할에 대조한다. `@Configuration`과 합성 설정 어노테이션으로 발견한 타입도 역할 대조 대상이며 어노테이션 선언 자체는 설정 인스턴스로 오인하지 않는다. `@Service`만으로는 애플리케이션 의미를 확정할 수 없다.
- 애플리케이션이 참조한 프로젝트 내부 타입은 실제 정의와 역할이 모두 필요하다. config가 참조한 프로젝트 내부 조립 대상도 정의·역할이 있어야 한다. config를 출발점에서 제외해도 누락 검증까지 생략하지 않는다. 비어 있거나 잘못된 패키지 범위, 미존재 등록, 중복 정의, 파일 누락·손상·가져온 목록 불일치는 준비 오류다.
- 겹친 역할, 애플리케이션으로 등록했지만 설정 어노테이션을 가진 타입, 외부 기술의 내부 역할 오등록은 준비 오류다. 반환 자료에 일부 타입이 남아도 최종 규칙은 미평가·위반 목록 없음·참조 수 0으로 멈춘다.
- 공통 부모·최상위 함수의 파일 파사드와 실제 중첩/익명 클래스도 역할에 연결한다. 애플리케이션에 딸린 보조 코드를 누락하거나 config 예외로 옮겨 숨기지 않는다. `$`나 synthetic 플래그만으로 전체 제외하지 않는다.

임의의 업무 코드를 사람이 도메인/config로 잘못 등록한 모든 경우를 도구가 판별할 수는 없다. 새 역할 등록의 의미는 코드 리뷰 대상이다. 한편 알려진 충돌·발견 범위 누락·설정 어노테이션 불일치는 자동으로 거절한다. 새 application 패키지 자체를 발견 범위에서 빠뜨리는 위험은 #20에서 전체 역할·배치 목록과 실제 출력 연결로 다시 확인한다.

### 재사용과 실제 배치

기존 `architecture-tests`, ArchUnit 1.4.2, JUnit·Kotlin Test, `ProductionScopeImporter`, `ScopeImportResult`·`ScopeProblem`, `ArchitectureViolation`, `belongsToRole`의 실제 포함 관계 처리와 독립 실행 명령을 재사용한다. ARCH-03의 준비 실패/미평가 계약도 그대로 따른다.

ARCH-01의 `ExternalTechnologyTypes`는 Spring 전체를 금지하므로 정책을 그대로 재사용하지 않는다. ARCH-03의 외부 정책은 정상 웹 타입을 허용하므로 ARCH-04와 같지 않다. 공통 수집·진단을 활용하되 다른 규칙의 허용표를 바꾸거나 거대한 공통 역할 프레임워크로 재작성하지 않는다.

**추가한 검사 파일:** `support/ApplicationBoundaryScope.kt`, `rules/ApplicationImplementationIndependence.kt`, `rules/ApplicationTechnologyPolicy.kt`. 테스트는 `ApplicationBoundaryScopeTest.kt`, `ApplicationBoundaryImportTest.kt`, `ApplicationBoundaryContractTest.kt`, `ApplicationBoundaryReferenceTest.kt` 네 클래스이며, Kotlin·Java 예제는 `fixtures/applicationboundary/`에 둔다. 공통 `ScopeContracts`에는 준비 오류 종류 4개만 추가했다.

예제는 실제 Spring `@Configuration`·`@Bean`·`@Transactional`과 DB/HTTP 타입을 사용한다. 기존 테스트 의존을 재사용하고 `spring-tx`를 테스트 전용으로 명시했다. 프레임워크 패키지를 흉내 낸 가짜 클래스로 검사를 증명하지 않는다. Spring 컨텍스트·DB·업무 예제 메서드는 실행하지 않는다.

</details>

<details markdown="1">
<summary>정상·위반·누락 사례와 기대값 근거 전체</summary>

## 정상·위반·누락 수용 사례

아래 기대 사례는 신규 41개 테스트에 연결해 검증했다. 예제의 이름은 제품 클래스 개명이 아닌 테스트용이다. 위반 유무만 검사하지 않고 출발·대상 쌍, 준비 오류 종류·대상, 위치 존재/부재를 확인한다. 정상 반대 사례를 함께 두어 전부 거절하는 구현이 통과하지 못하게 한다.

| 사례 | 입력·초기 조건 | 기대 결과와 근거 |
| --- | --- | --- |
| APP-01 정상 조율 | 유즈케이스 → 내부 Service → 포트; Service → 도메인 계산기/상태 객체. 반환은 도메인 명령·결과 | 준비 성공, 위반 0. application의 기존 허용 책임 |
| APP-02 실행 조율·메타데이터 | Coordinator가 등록한 실행기 진입 계약·발행 포트·Future를 사용. Service에 실제 `@Transactional`/DI 메타데이터 | 위반 0. 실행기 경계와 트랜잭션 지정 유지. 전체 흐름 원자성의 증거는 아님 |
| APP-03 역할과 이름 | `Service` 이름의 진입점은 application, `FakeUseCase` 이름의 저장 구현은 infrastructure | 진입점 정상 조율은 허용, 그 진입점의 `FakeUseCase` 참조는 위반. 이름으로 면제하지 않음 |
| APP-04 저장 구현 금지 | application이 Postgres/JPA 구현·NoOp 발행 구현·Spring Data Repository·영속 엔티티 각각 참조 | 금지 대상별 ARCH-04. 포트 인터페이스를 사용하는 정상 사례와 대조 |
| APP-05 HTTP 역의존 | application이 요청/응답 DTO·컨트롤러·응답 매퍼·예외 응답 처리기 각각 참조 | 각 금지 대상에 ARCH-04. 같은 값의 도메인 명령·결과 사용은 허용 |
| APP-06 외부 기술 경계 | application에서 실제 JdbcTemplate·EntityManager·ResponseEntity·웹 클라이언트 사용. 반대 사례는 Transactional·URI·컬렉션 | 명시 금지 기술만 위반. Spring/JDK 전체 금지나 전체 허용을 방지 |
| APP-07 정상 조립 | 등록된 config가 DB 구현 생성, 포트 반환, application 객체에 연결. 실제 Configuration/Bean 사용 | 준비 성공, 업무 위반 0, config는 조립 역할 수로 보고. application 본문은 별도로 검사 |
| APP-08 config 우회 | application이 config 주입/Bean 메서드 호출/메서드 참조 또는 컨테이너 검색 타입을 사용. 하위 컨테이너 타입도 포함 | application 출발점에서 위반. config의 정상 생성 방향과 구분. 상위 타입 미해석이면 준비 실패 |
| APP-09 주입·서명만 있는 위반 | 미사용 구현체 필드, 생성자·메서드 인자/반환, 배열·제네릭, 상속·어노테이션 값의 금지 타입 | 관측되는 직접 참조에 위반. 호출이 없다는 이유로 통과하지 않음 |
| APP-10 협력 코드의 우회 | 유즈케이스 → 정상 이름의 내부 helper/Service → 저장 구현. 공통 부모·최상위 확장 함수의 같은 변형 | 실제 금지 참조가 있는 helper/부모/파일 파사드의 위반. 유즈케이스만 검사하지 않음 |
| APP-11 메서드 참조·생성 코드 | 저장 구현 메서드/생성자 참조, 람다·중첩/익명 타입 안의 금지 사용 | 바이트코드에 참조/호출이 실제 존재하는지 먼저 확인하고 해당 출발점·대상·위치의 위반 검증. 정상 포트 참조도 함께 허용 |
| APP-12 포트 뒤 구현의 종료 경계 | application → 포트; 그 포트의 구현 → DB. 구현은 별도 infrastructure로 등록 | application 위반 0. 구현의 DB 의존을 호출자의 직접 의존으로 확장하지 않음 |
| APP-13 역할·발견 누락 | 새 application helper/설정 타입 미등록, config와 application 이중 등록, 업무 타입에 Configuration 부착, 외부 타입 역할 등록 | 해당 타입의 준비 오류. 설정 이름·어노테이션으로 조용히 제외하지 않음 |
| APP-14 출력·내부 참조 누락 | 빈 출력/출발점, 필수 타입 없음, 중복·손상 파일, 읽기 오류, 실제 발견/가져온 목록 불일치, application/config의 내부 참조 정의·역할 누락 | 원인·대상을 남기고 미평가. 실제 `.class` 임시 출력과 기존 수집기를 연결해 확인; config만 있는 범위도 통과 금지 |
| APP-15 보고의 일관성 | 순서를 바꾼 동일 입력, 동일 참조 근거의 중복, 행 없는 서명, 위반과 준비 오류가 함께 있음 | 결정적인 정렬·중복 제거, 행 추측 없음. 준비 오류가 있으면 부분 위반 없이 미평가·참조 수 0 |

### 실제로 확인한 기술 경계

합성 Configuration 발견과 어노테이션 선언 제외, 실제 GenericApplicationContext·사용자 컨테이너 하위 인터페이스 금지, 미해석 상속의 준비 실패를 확인했다. Kotlin의 보조·생성 코드와 Java의 실제 메서드/생성자 참조를 읽어 출발·대상·관측한 줄 번호를 검증했다. 행 없는 서명은 null로 보고한다. 테스트 상세와 입력별 한계는 [구현 가이드](architecture-04-review.md)에 기록했다. 보장 범위를 바꾸는 명세 변경은 없었다.

</details>

## 이번 PR의 완료 기준과 다음 구현 단위

- [x] APP-01~15의 정상·위반·누락 사례가 기대대로 동작하고, config 조립 허용과 application→config 금지를 구분한다.
- [x] 기존 수집부터 준비·판정·진단까지 연결한 예제가 있으며 빈 대상·역할 충돌·부분 결과로 거짓 통과하지 않는다.
- [x] 기존 ARCH-01·02·06·08 운영 검사와 ARCH-03 예제 검증을 유지한다. ARCH-04는 **예제 검증 / 운영 미적용**으로 보고한다.
- [x] 작은 실행 단위마다 기대값 근거와 실제 결과를 남기고, 이름·자료 수가 아닌 역할/허용 관계를 사람이 설명할 수 있도록 흐름과 소스를 연결한다.
- [x] 제품 이름·패키지·API·SQL·트랜잭션·실행기 동작을 변경하지 않고 #20–21 적용 책임을 남긴다.

구현 순서는 **① 역할 준비와 APP-01/07/13/14 → ② 포트 허용·구현/HTTP/config 금지 APP-02~08/12 → ③ 보조 코드·참조·진단 APP-09~11/15 → ④ 기존 검사 회귀와 설명 갱신**이다. 첫 테스트는 정상 조립과 업무 역할 충돌/누락을 같은 입력 준비 계약으로 확인하는 것이다. 예외부터 넓게 만들지 않는다.

실제 최종 검증은 `./gradlew build --no-daemon --continue --console=plain --rerun-tasks`로 수행했다. 총 30개 작업과 테스트 480개가 재실행됐으며 구조 237개·제품 243개가 모두 통과했다. 이후 예제의 `Qualifier` 적용 대상을 현재 동작과 같은 생성자 인자로 명시하고 `./gradlew :architecture-tests:test --tests '*ApplicationBoundary*Test' --no-daemon --console=plain`로 영향받은 ARCH-04 41개를 다시 확인했다. 보고서는 `architecture-tests/build/reports/tests/test/`와 `architecture-tests/build/test-results/test/`이며, 마지막 선택 실행으로 바뀌는 로컬 보고서와 별도로 전체 집계를 실행 근거 JSON에 보존한다.

**#20:** 실제 주문 application·matching application 이동과 함께 같은 규칙을 운영 출력에 연결한다. 저장 구현이 옛 위치여도 역할로 금지한다. **#21:** 포트·기술 구현 이동 뒤 역할을 갱신하고 config/조건부 Bean·SQL 계약을 유지한다. ARCH-05 이름/위치, ARCH-07 상태 접근과 #22–23의 순서·동시성·원자성·롤백은 별도 범위다.

**남은 상태:** ARCH-04 예제 검증은 완료했다. 역할 등록의 의미와 config 내부 업무 여부는 리뷰 대상이다. 운영 적용은 #20–21, 명명·위치는 ARCH-05, 상태·동시성·원자성은 ARCH-07/#22–23에 남는다. 게시·원격 CI·리뷰·병합 상태는 PR에서 따로 확인한다. 이 구현으로 #19 전체를 종료하지 않는다.

<!-- ARCH04_SOURCES_START -->
HTML의 ‘현재 코드 근거’에서 위 조립·업무 코드 원문을 펼칠 수 있다. 이 코드는 설계 입력인 기존 코드이며 ARCH-04 구현이 아니다.
<!-- ARCH04_SOURCES_END -->

<!-- ARCH03_HISTORY_START -->

# 구조 검사 명세 — #19 · ARCH-03 HTTP 진입 경계

대상: [#19 공통 구조 검사 기반 구현 및 명세 v1 적용](https://github.com/0Chord/coin-exchange/issues/19). 기준: PR #29가 병합된 `feature/phase-2/integration`의 **`b10027618f48d11e26b931531bc5e9e3cde4906e`**. 확인일: 2026-09-26.

**상태: 합의한 ARCH-03 로컬 구현·검증 완료.** 기존 합의 “HTTP 계층은 입력·응답을 변환하고 업무는 유즈케이스에 요청한다”를 구현했다. 새 예제 테스트 37개와 기존 검사를 합친 **구조 검사 196개**가 실제 재실행되어 실패·오류·skip 없이 통과했다. 이번 결과는 예제 검증이며 운영 ARCH-03은 미적용이다. [구현 흐름·코드](architecture-03-review.md)와 [실행 기록](architecture-03-verification.json)을 함께 읽을 수 있다.

## ARCH-03 · 먼저 읽을 핵심

**컨트롤러가 저장·매칭·정산을 직접 처리하지 못하게 하는 검사다.** 요청을 값 객체로 바꾸거나 결과를 응답 DTO로 옮기는 일은 허용한다. DTO는 HTTP로 주고받을 데이터를 담는 객체, 매퍼는 그 데이터를 변환하는 코드다.

| 코드에서 하는 일 | 판정 | 이유 |
| --- | --- | --- |
| 요청 → `Price`·명령 생성 → 등록한 주문 유즈케이스 호출 → 응답 변환 | 허용 | HTTP 변환과 업무 진입 책임을 구분함 |
| 컨트롤러 → `BalanceStore`·저장 구현 직접 사용 | 위반 | 유즈케이스의 조율을 건너뜀. 인터페이스도 예외 아님 |
| 컨트롤러 → 내부 예약·정산 작업 또는 매칭 엔진 직접 사용 | 위반 | 내부 작업을 HTTP 진입점으로 노출함 |
| 컨트롤러 → 매퍼 → 저장소 호출 | 매퍼 위치의 위반 | HTTP 보조 코드도 검사해 우회를 놓치지 않음 |
| 검사할 컨트롤러·역할 자료가 빠짐 | 준비 실패 | 확인 못 한 코드를 “위반 없음”으로 표시하지 않음 |

**이번 결과는 검사기의 예제 검증이다.** 예제 코드에서 위반을 잡아도 실제 주문 API가 준수한다고 보고하지 않는다. 실제 이름·폴더 이동과 운영 적용은 #20–21에서 이어간다.

## 허용·금지와 검사 범위

기존 C06과 기능 `api`의 의존 경계를 구체화한다. 클래스 이름의 `Controller`, `Service`, `UseCase` 접미사는 판정 근거로 쓰지 않는다. 이름·폴더 자체의 적합성은 ARCH-05다.

| 출발 역할 | 허용하는 내부 대상 | 금지하는 내부 대상 |
| --- | --- | --- |
| 컨트롤러 | 등록한 유즈케이스, HTTP DTO·매퍼·입력 변환 도우미, 등록한 입력·출력 도메인 데이터 | 다른 컨트롤러, 내부 Service·Coordinator, 엔진·실행기·가변 주문장, 저장/발행 포트와 구현, 영속 엔티티·Repository, 설정 조립 객체 |
| DTO·매퍼·입력 변환 도우미·변환 공통 부모 | 같은 HTTP 변환 역할과 등록한 입력·출력 데이터 | 위 금지 대상 및 유즈케이스 호출. 변환 코드에 업무 조율을 맡기지 않음 |
| 유즈케이스·내부 협력자·저장 구현 | 이번 규칙의 검사 출발점이 아님 | 이들의 내부 방향은 ARCH-01/02/04/06 등 각 규칙이 담당 |

- **호출만 보지 않는다.** 금지 역할에 대한 생성자 주입·필드·인자·반환·상속·어노테이션·바이트코드에 남은 배열/제네릭 참조도 금지한다. 호출 전부터 잘못된 구조를 막는다.
- **HTTP 변환은 허용한다.** 현재의 식별자·가격·수량 구성, enum 사용, 명령 생성, 이벤트 읽기와 응답 변환을 허용 데이터로 등록한다. 순수 도메인이라는 이유만으로 `Balance.reserve` 같은 모든 업무 동작을 허용하지 않는다. 업무 객체는 변환 데이터로 등록하지 않는다.
- **외부 기술:** 웹 매핑 어노테이션·응답 타입·검증 메타데이터와 일반 언어/컬렉션 기능을 허용한다. 직접 DB 접근(`java.sql.`, `javax.sql.`, `org.springframework.jdbc.`, `jakarta.persistence.`, `org.springframework.data.repository.`, `org.springframework.data.jpa.repository.`) 및 대표 외부 요청 API(`java.net.http.`, `org.springframework.web.client.RestTemplate`, `org.springframework.web.client.RestOperations`, `org.springframework.web.client.RestClient`와 중첩 계약, `org.springframework.web.reactive.function.client.WebClient`와 중첩 계약)는 금지한다. Spring 전체를 금지하거나 `org.springframework.web.*` 전체를 허용하지 않는다. 모든 외부 라이브러리·모든 I/O를 식별하는 규칙은 아니다.
- **역할은 구체 목록으로 입력한다.** 유즈케이스 인터페이스를 등록할 수도, 현재처럼 진입점 클래스를 등록할 수도 있다. 인터페이스 구현체라는 이유로 일괄 허용하지 않는다. 새 역할과 예외는 대상·이유·회귀 사례를 함께 정한다.
- **데이터 의미의 한계:** 등록한 값 타입 내부 메서드가 변환인지 업무 판단인지는 타입 의존만으로 증명하지 못한다. 값 타입의 모든 메서드에 새로운 허용 이름 목록을 만들지 않고 의미 리뷰로 확인한다. DTO가 올바른 JSON을 만드는지도 별도 테스트다.

이 검사는 **어디를 참조할 수 있는가**를 검사한다. 모든 HTTP 메서드가 유즈케이스를 정확히 한 번 호출한다는 보장은 만들지 않는다. 입력 오류로 호출 전에 거절되는 경로도 정상이며, 분기별 호출 여부·횟수·순서는 #20의 API 동작 테스트가 확인한다. 공통 부모에 HTTP 업무 진입 처리가 있다면 컨트롤러 역할로 등록하고, 단순 변환 부모와 구분한다.

## 입력 → 판단 → 통과·실패 보고

1. **예제 코드 읽기:** 별도 예제 디렉터리의 컴파일 결과 전체를 읽는다. 운영 코드 수집 결과와 합치지 않는다.
2. **대상 준비 확인:** 발견한 컨트롤러·API 보조 타입, 명시한 역할 목록과 필수 타입을 대조한다. 빈 대상·등록 누락·역할 충돌·미해석 내부 타입이 있으면 미평가로 종료한다.
3. **직접 참조 검사:** 모든 API 출발 타입에서 허용·금지 역할과 명시한 외부 기술을 비교한다. 메서드 참조와 실제로 남은 생성 코드도 포함한다. 유즈케이스 본문을 재귀 실행하지 않는다.
4. **보고:** 자료가 정상이면 통과 또는 위반을 보고한다. 준비 실패와 위반을 섞어서 통과로 표시하지 않는다.

```mermaid
flowchart TD
  A[예제 출력과 역할 목록] --> B[대상 누락과 역할 충돌 확인]
  B -->|자료 부족| C[준비 실패 · ARCH-03 미평가]
  B -->|정상| D[HTTP 타입의 직접 참조 검사]
  D -->|금지 대상 있음| E[위반 · 출발 타입과 금지 대상 보고]
  D -->|금지 대상 없음| F[예제 범위 통과 · 운영은 미적용]
```

| 결과 | 필수 보고 내용 |
| --- | --- |
| 준비 실패 | `ARCH-03 미평가`, 누락·충돌한 타입/역할/출력과 이유. 최종 위반 목록은 비우고 부분 판정을 내지 않음 |
| 위반 | `ARCH-03`, 출발 타입·역할, 금지 대상·역할, 참조 종류, 확인 가능한 파일·행, 본 명세 경로 |
| 통과 | 읽은 API 타입·컨트롤러·유즈케이스 역할 수, 검사한 직접 참조 수, 준비 오류·위반 0, **예제 검증 / 운영 미적용** |

행 정보가 없으면 없다고 표시한다. 동일 근거는 중복 제거하고 입력 순서와 무관하게 정렬한다. 주입 타입과 본문 호출처럼 다른 근거는 잃지 않는다. “실제 호출 순서를 확인했다”거나 “전체 거래가 안전하다”는 표현은 쓰지 않는다.

## #19의 예제 검증과 #20–21의 실제 적용

| 시점 | 이 단계에서 끝낼 것 | 여기서 하지 않는 것 |
| --- | --- | --- |
| **#19 ARCH-03** | 재사용할 검사 함수, API 역할 준비 검증, 정상·위반·누락 예제. 기존 운영 ARCH-01/02/06/08 회귀 확인 | 운영 ARCH-03 판정, 제품 클래스 개명·이동, API/Bean/DB 동작 변경 |
| **#20** | `SubmitOrderUseCase`·`CancelOrderUseCase`, 주문 `api`/`application`, `MatchingCoordinator` 이행과 동시에 실제 ARCH-03 적용. DTO·매퍼와 기존 위치의 저장 대상도 빠짐없이 등록 | 저장 구현 전체 이동, SQL 변경, 구조 검사만으로 API 동작 보존 주장 |
| **#21** | 포트·저장 구현 이동에 맞게 역할을 갱신하고 같은 ARCH-03을 계속 적용. 새 경로의 기술 구현 직접 접근도 금지 | ARCH-03 적용을 이때까지 미루거나 구버전 패키지 전체를 예외 처리 |

#20의 목표 HTTP 위치는 `com.exchange.core.api.order.api`, 진입점·주문 협력자는 `com.exchange.core.api.order.application`, 매칭 협력자는 `com.exchange.core.api.matching.application`이다. 현재 `com.exchange.core.api` 아래에 서비스·저장 구현도 섞여 있으므로 그 접두사 전체를 HTTP 역할로 분류하지 않는다. #21의 저장소가 아직 옛 위치여도 정확한 역할 등록으로 금지할 수 있어야 한다.

ARCH-04·05 예제는 후속 구현 단위다. ARCH-07의 상태 접근·DB·실행기 동작은 #22–23에 남긴다. ARCH-03 하나로 #19 전체를 종료하지 않는다.

<details markdown="1">
<summary>현재 코드 근거와 재사용할 검사 기반</summary>

## 현재 사실과 책임 배치

아래는 구현 전 통합 `b100276`의 소스 확인 결과다. 최종 구조 검사 실행은 하단 기록으로 구분한다. 제품 코드는 변경하지 않았다.

| 실제 코드 | 확인한 책임 / 설계에 반영할 점 |
| --- | --- |
| [MatchingController](https://github.com/0Chord/coin-exchange/blob/b100276/app-api/src/main/kotlin/com/exchange/core/api/matching/MatchingController.kt) | `submitOrder`와 `cancelOrder`가 입력 값·명령을 만든 뒤 제출/취소 서비스를 호출하고 결과를 DTO로 변환함 |
| [MatchingDtos](https://github.com/0Chord/coin-exchange/blob/b100276/app-api/src/main/kotlin/com/exchange/core/api/matching/MatchingDtos.kt), [MatchingEventResponseMapper](https://github.com/0Chord/coin-exchange/blob/b100276/app-api/src/main/kotlin/com/exchange/core/api/matching/MatchingEventResponseMapper.kt) | 주문 enum·매칭 이벤트·값 프로퍼티를 사용함. 매퍼는 Kotlin 최상위 확장 함수라 파일 파사드(컴파일된 함수 보관 클래스)도 대상이어야 함 |
| [OrderSubmissionService](https://github.com/0Chord/coin-exchange/blob/b100276/app-api/src/main/kotlin/com/exchange/core/api/order/OrderSubmissionService.kt), [OrderCancellationService](https://github.com/0Chord/coin-exchange/blob/b100276/app-api/src/main/kotlin/com/exchange/core/api/order/OrderCancellationService.kt) | 현재 외부 업무 진입점. 내부 예약·정산·예약 해제와 매칭 조율을 호출함. 아직 UseCase로 개명되지 않음 |
| [MatchingControllerTest](https://github.com/0Chord/coin-exchange/blob/b100276/app-api/src/test/kotlin/com/exchange/core/api/matching/MatchingControllerTest.kt) | 정상 접수·체결·취소, 없는 주문, 가격 0, 중복, 미지원 타입, 타인 취소, 반복 취소 사례가 있음. API 이행 시 재사용할 동작 근거 후보 |
| [ProductionArchitectureTest](../architecture-tests/src/test/kotlin/com/exchange/architecture/ProductionArchitectureTest.kt) | P01·P02·P03·P04가 각각 ARCH-01·02·06·08을 운영 코드에 적용함. ARCH-03 운영 검사는 아직 없음 |

현재 코드로 확인한 허용 데이터의 시작 목록은 `core.common`의 `MarketId`, `OrderId`, `UserId`, `Price`, `Quantity`, `core.order`의 `Side`, `OrderType`, `TimeInForce`, `core.matching`의 제출·취소 명령과 `MatchingEvent` 및 네 이벤트 타입이다. 접두사는 `com.exchange.`이며 패키지 전체 허용 목록이 아니다. #19 예제는 대응하는 최소 데이터 역할을 쓰고, #20에서 실제 전체 이름과 명령/이벤트 상위 계약까지 누락 없이 등록한다.

### 재사용과 새로 필요한 부분

- 기존 `architecture-tests` 모듈, ArchUnit **1.4.2**, JUnit·Kotlin Test, 독립 `:architecture-tests:test` 경로를 유지한다. 서버·DB·Docker를 띄우지 않는다.
- `ScopeImportResult`·`ScopeProblem`의 준비 실패 분리, `ArchitectureViolation`의 규칙/위치 진단, `belongsToRole`의 실제 포함 관계 처리와 기존 정상·위반 어설션 방식을 재사용한다.
- `RoleClassifier`는 순수 도메인·포트·실행기용이다. HTTP 역할을 여기에 억지로 섞지 않는다. HTTP 대상 준비와 방향 검사만 작은 별도 책임으로 추가한다.
- 구현 파일: `support/HttpBoundaryScope.kt`(발견·역할 검증), `rules/HttpEntryBoundary.kt`(허용/금지 판단), `HttpEntryBoundaryContractTest.kt`(검사 계약), `fixtures/httpboundary/`(독립 예제). 역할 준비는 `HttpBoundaryScopeTest.kt`, 실제 출력 연결은 `HttpBoundaryImportTest.kt`로 나눠 검증했다.
- 실제 Spring `@Controller`·`@RestController`/매핑·응답 타입을 쓰는 예제에는 `spring-web` 테스트 의존이 필요하다. BOM 관리 버전의 `spring-web`과 직접 JDBC 예제용 `spring-jdbc`를 `testImplementation`으로만 추가했다. 프레임워크 이름을 흉내 낸 가짜 클래스로 검증하지 않는다.

### 대상 준비와 누락 방지 계약

예제 묶음에는 ① 읽을 출력/패키지 범위, ② 필수 타입, ③ 역할 목록이 각각 있어야 한다. 검사기가 고른 타입 목록을 그대로 기대 목록으로 복사하지 않는다.

1. 출력 범위 전체를 발견한 목록과 실제 가져온 클래스를 대조한다. 역할 목록에 적힌 타입만 읽는 방식으로 누락을 숨기지 않는다. 해석용 외부 타입은 출발점에 넣지 않는다.
2. 예제 안의 `@Controller`·`@RestController` 및 그 메타 어노테이션을 가진 타입은 역할 등록과 독립적으로 발견한다. 등록에 없는 컨트롤러, 등록됐지만 없는 타입, API 묶음의 미분류 타입은 준비 실패다. 컨트롤러가 적어도 하나 있어야 하며 이번 업무 예제에는 유즈케이스 역할도 하나 이상 있어야 한다.
3. DTO·매퍼·API 부모/도우미, 유즈케이스, 데이터, 금지 협력자/포트/구현은 서로 충돌하지 않게 분류한다. 동일 타입을 DTO와 저장소처럼 이중 등록하면 실패한다. 이름만 UseCase인 내부 작업은 계속 금지한다.
4. Kotlin 중첩·람다·파일 파사드를 일괄 제외하지 않는다. 실제 포함 관계가 있는 타입은 소유 역할로 이어받고, 최상위 함수 파사드는 발견 목록에서 명시적으로 분류한다. 연결할 수 없는 내부 생성 타입은 조용히 제외하지 않는다.
5. API가 참조한 프로젝트 내부 타입의 정의·소속·역할이 없으면 준비 실패다. 예제 출력 일부를 지우거나 클래스 읽기가 실패한 경우도 같다. 미해석 타입을 JDK/외부 라이브러리처럼 취급하지 않는다.
6. 등록된 유즈케이스의 본문과 그 협력 작업까지 API 규칙으로 순회하지 않는다. API 부모·매퍼의 본문은 각각 검사 출발점이므로 그 안의 금지 호출을 잡는다. 프레임워크 프록시의 실제 주입 대상과 동적 호출 그래프는 이 검사의 보장이 아니다.

이 준비 계약은 이번 예제에서 검증한다. 운영 컨트롤러 발견·새 패키지 누락 방지는 #20에서 같은 입력 계약을 실제 출력에 연결하며 확인한다. 예제 스캔을 운영 전체 탐색의 증거로 대체하지 않는다.

</details>

<details markdown="1">
<summary>정상·위반·누락 사례와 기대값 근거</summary>

## 정상·위반·누락 수용 사례

아래 ID는 **테스트 작성용 사례 번호**이며 구현 완료 번호가 아니다. 한 행의 변형은 필요한 만큼 분리해 테스트한다. 기대값은 C06·허용 표에서 먼저 정하고 검사기의 출력으로 만들지 않는다.

| ID | 예제 입력 | 기대 결과와 근거 |
| --- | --- | --- |
| HTTP-01 정상 업무 요청 | 입력 DTO → 식별자·가격·명령 생성 → 등록 진입점 → 이벤트·응답 변환 | 준비 정상, 위반 0. 값 객체 구성·검증은 HTTP 입력 변환에 필요한 허용 경로 |
| HTTP-02 역할과 이름 | 이름이 Service인 등록 진입점과 인터페이스 진입점 각각 호출 | 위반 0. 이름 규칙은 ARCH-05이며 인터페이스 사용을 강제하지 않음 |
| HTTP-03 HTTP 지원 | 실제 Spring 컨트롤러/매핑·요청 어노테이션, DTO/enum, 허용 응답 타입 사용 | 위반 0. 웹 진입에 필요한 기술 사용을 금지하지 않음 |
| HTTP-04 저장 경계 | Store 인터페이스, 그 구현체, Repository, 영속 엔티티 각각 직접 사용 | 각 금지 대상에 ARCH-03. 인터페이스나 저장 읽기라고 업무 진입을 우회할 수 없음 |
| HTTP-05 내부 업무 | 예약·정산 Service, Coordinator, 엔진, 실행기, 주문장 각각 사용. 그중 하나는 이름을 UseCase로 꾸밈 | 각각 ARCH-03. 실제 역할로 판정하며 이름으로 면제하지 않음 |
| HTTP-06 타입만 보유 | 저장 타입을 주입만 하고 미사용. 금지 타입이 인자·반환·필드·상속·배열·제네릭에만 남는 변형 | 관측되는 금지 참조에 ARCH-03. “아직 호출 안 함”은 허용 사유가 아님 |
| HTTP-07 메서드 참조 | API 본문의 `store::save`, 금지 구현체의 메서드 참조 | ARCH-03. 실행하지 않아도 외부 작업으로 넘길 참조가 생김. 컴파일 결과에 참조가 남았는지 먼저 확인 |
| HTTP-08 변환 코드 우회 | 컨트롤러 → 매퍼/DTO 메서드/최상위 확장 함수 → 저장소. API 부모에 금지 호출이 있는 변형 | 실제 호출이 들어 있는 API 보조 타입에서 ARCH-03. 컨트롤러 행을 임의로 만들어 보고하지 않음 |
| HTTP-09 정상 조율의 끝 | 컨트롤러 → 유즈케이스 → 내부 Service → Store | API 규칙 위반 0. 유즈케이스의 정당한 내부 의존까지 HTTP 위반으로 확장하지 않음 |
| HTTP-10 변환 책임 초과 | DTO·매퍼가 유즈케이스 호출, 컨트롤러가 다른 컨트롤러/설정 조립 객체 사용 | ARCH-03. 업무 요청은 컨트롤러의 등록 진입점 호출로 제한 |
| HTTP-11 직접 외부 작업 | HTTP 계층의 `JdbcTemplate`·JPA 저장 API·HTTP 클라이언트 사용 | 명시 기술 목록의 ARCH-03. 정상 웹 어노테이션/응답 반대 사례와 함께 확인 |
| HTTP-12 빈 대상·필수 타입 누락 | 빈 입력, 컨트롤러 0개, 필수/등록된 컨트롤러 또는 유즈케이스 클래스 누락 | 미평가, 정확한 누락 타입/역할. 컴파일 실패를 이 사례의 성공으로 세지 않음 |
| HTTP-13 미등록·충돌 | 발견한 새 컨트롤러를 등록하지 않음, API 보조 타입 미분류, DTO/저장소 이중 역할 | 미평가. 기존 목록만 검사하는 거짓 통과를 막음. 직접/메타 어노테이션 모두 확인 |
| HTTP-14 불완전 입력 | 내부 대상 정의 누락, 가져온 클래스 누락/중복·읽기 실패 | 미평가, 준비 오류 대상. 다른 정상 부분의 위반 0으로 전체 성공을 만들지 않음 |
| HTTP-15 생성 코드·순서 | 금지 호출을 가진 람다/중첩 타입·파일 파사드, 입력 순서 변경, 동일 근거 반복 | 금지 참조 유지, 결과 정렬·중복 제거. 명시 근거 없는 생성 코드 전체 면제 없음 |
| HTTP-16 진단과 실패 결합 | 위반과 누락이 동시 존재, 위치 정보 없는 참조 | 누락이면 전체 미평가·최종 위반 없음. 완전 입력의 위치 없는 위반은 파일/행 부재를 정직하게 표시 |

수용 조건은 오류 발생 여부만이 아니다. 위반 사례에서는 **규칙 ID·출발 타입·금지 대상·관측된 근거**를 고정 기대값으로 대조하고, 준비 오류에서는 누락/충돌 대상을 대조한다. 정확히 비교할 수 있는 범위에서 예상 위반 집합을 비교해 추가 오탐도 막는다. 발생하지 않은 소스 행을 기대값으로 만들지 않는다.

### 구현에서 확인한 기술 근거

실제 Spring 메타 어노테이션 발견, Kotlin 최상위 함수·람다·익명/중첩 타입·메서드 참조, 금지 타입의 제네릭/배열 표기를 예제로 확인했다. Kotlin이 참조를 별도 클래스의 호출로 바꾸는 경우와 JVM 메서드·생성자 참조 자체를 구분하려고 작은 Java 예제도 실행 검사했다. 참조가 바이트코드에 없다면 탐지했다고 보고하지 않고 기대 범위를 정정한다. 거짓 통과를 만들기 위해 예제를 빼지 않는다.

ArchUnit은 바이트코드를 가져와 의존·접근을 검사하며, 누락된 타입 해석과 빈 대상은 별도 주의가 필요하다. [공식 가이드](https://www.archunit.org/userguide/html/000_Index.html#_the_core_api)의 개념을 참고하되 현재 설치 버전 1.4.2에서의 동작은 위 예제로 확인한다. Spring의 `@RestController`와 컨트롤러 어노테이션 관계는 [공식 선언 문서](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-controller/ann.html)를 근거로 한다. 최신 웹 문서의 버전·예제를 그대로 의존성 업그레이드 지시로 사용하지 않는다.

</details>

## 이번 PR의 완료 기준과 다음 구현 단위

아래는 이번 로컬 구현에서 확인한 조건이다. PR 게시·원격 CI·독립 리뷰·제품 운영 적용과 구분한다.

- [x] HTTP-01~16의 정상·위반·누락 기대값을 검토하고 테스트로 확인한다. 도구가 같은 조건에서 허용 사례도 통과시켜야 한다.
- [x] 예제 출력과 역할 준비가 불완전하면 ARCH-03을 미평가로 보고한다. 예제는 기존 운영 수집을 오염시키지 않는다.
- [x] 컨트롤러·DTO·매퍼의 금지 의존과 관측되는 참조 형태를 검사하고 규칙·타입·위치를 보고한다.
- [x] 기존 ARCH-01·02·06·08의 운영 검사와 회귀 테스트를 유지한다. 새 ARCH-03은 보고서에 **예제만 검증 / 운영 미적용**으로 명시한다.
- [x] #20의 운영 활성화와 #21의 저장 이동 후 유지 항목을 인계한다. 제품 코드·API URL/JSON·DB/트랜잭션·주문장 동작은 변경하지 않는다.
- [x] 사람에게 정상 요청, 저장소 우회, 대상 누락을 입력 → 판단 → 결과로 설명하고 실행 결과·한계를 연결한다.

작은 구현 순서: **① HTTP-01/02/12/13으로 대상 준비·역할 계약 → ② HTTP-04/05/09로 허용/금지 기본 판정 → ③ 나머지 참조 형태·변환 우회·진단 사례 → ④ 전체 구조 검사 회귀·HTML 근거 갱신.** 각 단위에서 테스트 작성 → 기대값 검토 → 최소 구현 → 검증을 이어간다. 사용자에게 매 단계 실행 허가를 다시 요구하는 절차는 추가하지 않는다.

실제 실행 명령은 `./gradlew :architecture-tests:test --tests '*HttpEntryBoundaryContractTest' --no-daemon --console=plain --rerun-tasks`, 이후 `./gradlew :architecture-tests:test --no-daemon --console=plain --rerun-tasks`다. 대상 준비·실제 파일 연결 테스트도 포함해 실행했다. 보고서는 기존 `architecture-tests/build/reports/tests/test/index.html`과 `architecture-tests/build/test-results/test/`를 사용한다. Red는 컴파일·입력 준비가 정상인 상태에서 의도한 기대값이 실패해야 한다.

**중요한 정책 미결정은 현재 없다.** 위 기술 사례의 직접 참조를 현재 ArchUnit 1.4.2에서 확인했다. 실제 탐지 가능 범위가 계약과 다르면 해당 차이만 사용자와 논의한다. 호출 순서·응답 정확성·동시성·원자성·롤백·리플렉션/프록시를 통한 실제 대상·임의 외부 I/O의 전수 검증은 이번 완료 기준에 포함하지 않는다.

## 로컬 구현·검증 기록

- 첫 대상 준비 6개 실패 → 구현 후 통과. 기본 판정은 4개 중 3개 실패 → 구현 후 통과했다. 정상 유즈케이스 내부 호출 사례는 처음부터 허용됐다.
- 역할 오등록 반례로 외부 기술을 DATA로 위장하는 입력을 확인해 거절하도록 보완했다. 프로젝트 범위의 역할 등록만 받고, 명시한 외부 기술 금지는 역할보다 우선한다.
- 최종 집중 검사: **37개 통과**. 실제 파일 누락·중복·손상·읽기 실패, 메서드/생성자 참조 위치까지 포함한다.
- `:architecture-tests:test --rerun-tasks`: **196개 실제 실행, 실패·오류·skip 0**. 기존 운영 P01~P04도 통과했다.
- 독립 명령 dry-run: 다른 모듈의 `test`가 선행 작업에 없음. dry-run 표기의 SKIPPED는 테스트 생략 결과가 아니다.
- 전체 `build --no-daemon --continue`: 성공, **30개 작업 UP-TO-DATE**. 최신 구조 테스트 실행 근거는 바로 위 별도 재실행이며, 제품 테스트를 새로 모두 돌렸다고 보고하지 않는다.
- HTML은 세 흐름과 실제 코드·테스트·내용 해시를 연결한다. 기대값 검토와 구현 검증은 같은 작성 AI가 수행했다. 제품 코드 변경, 새 PR·원격 CI·이슈/보드 갱신은 하지 않았다.

[세부 실행 기록](architecture-03-verification.json)에는 명령, 테스트별 결과, 소스 해시와 로컬 로그 위치를 담았다. 로컬 임시 로그는 저장소 첨부물이 아니며 원격에서 그대로 열 수 있다고 가정하지 않는다.

<!-- ARCH08_HISTORY_START -->

# 구조 검사 명세 — #19 · ARCH-08 상세 설계

대상: [#19 공통 구조 검사 기반 구현 및 명세 v1 적용](https://github.com/0Chord/coin-exchange/issues/19). 기준: PR #28이 병합된 통합 브랜치 `feature/phase-2/integration`의 **`db26dfcead285df9e713087d3bbba5bca0829f3f`**. 확인일: 2026-09-26.

**상태: 합의한 ARCH-08 로컬 구현·검증 완료.** 최종 전체 build에서 구조 검사 159개를 실제 실행해 실패·오류·skip 없이 통과했다. 기존 제품 테스트는 해당 build에서 UP-TO-DATE 결과를 재사용했다. 실행 당시 변경 스냅샷의 소스 해시와 명령·결과는 [검증 기록](architecture-08-verification.json)에 남긴다. 외부 테스트 도구도 명시 목록으로 검사한다는 합의를 반영했다. 기존 ARCH-01·02·06의 기록은 뒤쪽에 보존한다. [구현 흐름과 실제 코드](architecture-08-review.md)를 함께 읽을 수 있다.

## ARCH-08 · 먼저 읽을 핵심

**운영 코드가 테스트·벤치마크 코드 없이도 독립적으로 구성되는지 검사한다.** 두 근거를 함께 본다. 실제 코드에 남은 참조와, 아직 코드에서 사용하지 않아도 Gradle에 추가한 직접 의존이다.

| 사례 | 결과 | 이유 |
| --- | --- | --- |
| 주문 처리 코드가 도메인 값 사용 | ARCH-08 허용 | 운영 코드끼리의 방향은 ARCH-02가 별도로 검사 |
| 테스트 또는 JMH가 매칭 엔진 사용 | 검사 출발점에서 제외 | 제품을 검증·측정하기 위한 정상 방향 |
| 운영 코드가 테스트 도우미 또는 JMH 타입 사용 | ARCH-08 위반 | 제품이 검증·측정 코드에 기대게 됨 |
| 운영 `runtimeOnly`에 테스트 도구 추가, 코드 사용은 없음 | ARCH-08 위반 | 실행 의존에 테스트 도구를 넣은 사실도 검사 |
| 입력 목록이 빠지거나 참조 대상의 내부 소속이 불명 | 준비 실패 | 확인하지 못한 것을 위반 0건으로 표시하지 않음 |

**이번 PR의 한 결과:** 운영 여섯 모듈에 ARCH-08을 적용하고, 정상·위반·누락 예제와 실제 검사 결과를 연결한다. #19 전체 종료, 이름·폴더 이동, 거래 동작 변경은 포함하지 않는다.

## 허용·금지와 검사 범위

여기서 **main**은 제품 실행 코드, **소스셋**은 main/test처럼 용도별로 나눈 코드 묶음, **fixture**는 테스트가 재사용하는 준비 데이터·도우미 코드다. **Gradle 선언**은 이 코드가 사용할 프로젝트나 라이브러리를 빌드 설정에 적은 것이다.

- **출발점:** `domain-common`, `domain-fee`, `domain-order`, `domain-ledger`, `domain-matching`, `app-api`의 main 클래스 전체 및 main 컴파일·런타임 구성. 포트·실행기·설정·인프라도 제외하지 않는다.
- **금지 목적지:** 비운영 등록 `architecture-tests`, `benchmark-jmh`의 출력, 각 프로젝트의 main 이외 소스셋 출력(test, testFixtures, jmh 등), 아래 명시한 테스트 도구. 이름에 Test/Fixture가 있다는 이유만으로 판정하지 않는다.
- **허용:** 테스트/JMH의 운영 코드 사용, `testImplementation`·`testRuntimeOnly` 같은 테스트 전용 구성, JDK/Kotlin 일반 값과 운영 라이브러리. 단, 테스트 이름의 구성을 main이 상속하면 main 의존으로 검사한다.
- **직접성:** 바이트코드에 남은 직접 참조와 main 구성에 직접 추가되거나 구성 상속으로 포함된 선언을 검사한다. 다른 라이브러리의 모든 전이 의존을 운영 코드의 직접 선언으로 펼치지 않는다.
- **보존:** ARCH-01·02·06의 정책, 운영 대상 누락·중복·오염 거절, DB 없이 실행하는 독립 구조 검사 명령, 기존 테스트/벤치마크의 정상 사용.

### 합의한 외부 테스트 도구 정책

버전 문자열과 관계없이 다음 **구체 정책**으로 판정한다. `org.springframework.*`·`org.jetbrains.kotlin:*` 전체나 이름에 `test`가 들어간 모든 라이브러리를 금지하지 않는다. 새 도구는 사용 목적·허용 반대 사례와 함께 목록을 갱신한다. 목록 밖을 안전하다고 인증하지 않는다.

| 도구 | 바이트코드 타입 접두사 | Gradle 직접 의존 좌표 |
| --- | --- | --- |
| JUnit | `org.junit.`, `junit.` | `org.junit.jupiter:*`, `org.junit.platform:*`, `org.junit.vintage:*`, `junit:junit` |
| Kotlin Test | `kotlin.test.` | `org.jetbrains.kotlin:kotlin-test`, 같은 group의 `kotlin-test-*` |
| Testcontainers | `org.testcontainers.` | `org.testcontainers:*` |
| JMH | `org.openjdk.jmh.` | `org.openjdk.jmh:*` |
| ArchUnit | `com.tngtech.archunit.` | `com.tngtech.archunit:*` |
| Spring 테스트 지원 | `org.springframework.test.`, `org.springframework.boot.test.`, `org.springframework.boot.testcontainers.`, 현재 사용하는 `org.springframework.boot.data.jpa.test.`, `org.springframework.boot.jdbc.test.` | `org.springframework:spring-test`; Boot 목록은 아래 참조 |

Boot의 group은 `org.springframework.boot`로 한정한다. 초기 artifact 목록은 `spring-boot-test`, `spring-boot-test-autoconfigure`, `spring-boot-testcontainers`, `spring-boot-starter-actuator-test`, `spring-boot-starter-data-jpa-test`, `spring-boot-starter-kafka-test`, `spring-boot-starter-validation-test`, `spring-boot-starter-webmvc-test`, `spring-boot-starter-websocket-test`다. 기존 빌드에서 사용하는 테스트 starter와 직접 사용하는 테스트 API를 근거로 정했다. 다른 Boot 테스트 모듈의 직접 사용은 도입 시 목록을 보완한다.

의존 제약(constraint)과 버전만 관리하는 BOM은 런타임 도구 추가와 구분한다. 테스트 fixture를 명시적으로 선택한 의존은 원래 운영 프로젝트/라이브러리라도 금지한다. 외부 라이브러리의 재포장·음영 처리나 모든 테스트 도구를 자동 식별하는 기능은 아니다.

## 입력 → 판단 → 통과·실패 보고

1. **Gradle이 자료 전달:** 실제 프로젝트·운영/비운영 등록, main 클래스 출력, 소스셋별 출력 위치, main compile/runtime 직접 의존 기록을 전달한다. 구성에 의존이 0개여도 구성 기록은 있어야 한다.
2. **입력 확인:** 기존 운영 수집을 유지하고, 금지 목적지를 구분할 보조 목록을 따로 확인한다. 테스트 클래스를 운영 검사 대상으로 합치지 않는다. 목록 누락·손상·소속 모호함은 준비 실패다.
3. **코드 참조 판단:** 각 운영 클래스의 직접 참조를 실제 출력 소속 또는 명시한 외부 타입 정책과 비교한다. 인자·반환·필드·상속·어노테이션·호출·생성 코드 등에 남은 참조를 검사한다. 본문이나 테스트를 실행하지 않는다.
4. **Gradle 선언 판단:** main에 보이는 직접 선언 중 비운영 프로젝트, 테스트 fixture 선택, 명시된 외부 테스트 도구를 찾는다. 미사용 `compileOnly`·`runtimeOnly`와 상속 구성도 포함한다.
5. **한 결과로 보고:** 필요한 입력이 모두 준비되어야 ARCH-08을 평가한다. 한쪽 준비가 실패하면 전체 미평가이며 부분 위반 목록을 최종 판정으로 내지 않는다. 준비가 정상이고 금지 의존이 있으면 위반, 없으면 이번 범위에서 통과다.

| 결과 | 보여줄 내용 |
| --- | --- |
| 준비 실패 | `ARCH-08 미평가`, 자료 종류·누락/충돌/읽기 실패 대상·이유. Gradle 컴파일/해석 자체 실패는 검사 전 실패로 구분 |
| 규칙 위반 | `ARCH-08`, 코드/Gradle 근거 구분, 출발 모듈·타입/구성, 금지 대상·목적지 소속/도구, 가능한 소스 파일·행, 명세 링크 |
| 통과 | 운영 모듈·클래스 수, 확인한 소스셋/출력 상태, main 구성 수, 조사한 참조·선언 수, 위반 0, 미검증 범위 |

코드 참조와 Gradle 선언은 같은 모듈을 가리켜도 근거가 다르므로 둘 다 남긴다. 한 Gradle 선언이 compile/runtime 양쪽에 보이면 한 진단에 두 근거를 보존한다. 정렬과 중복 제거는 입력 순서에 영향받지 않으며, 위치가 없으면 `행 정보 없음`으로 표시한다.

<details markdown="1">
<summary>구현 담당자를 위한 기존 코드·자료 수집·책임 경계</summary>

### 설계 때 확인한 기존 코드와 이번 연결

- [ProductionScope](../architecture-tests/src/test/kotlin/com/exchange/architecture/support/ProductionScope.kt): 운영 6개 모듈과 비운영 모듈 등록, 필수 역할, 금지 출력 입력을 제공한다.
- [빌드 연결](../architecture-tests/build.gradle.kts): main의 classes만 선행한다. 기존 forbiddenOutputs를 유지하고 `isolation-inputs.gradle.kts`가 모듈·소스셋 소속과 파일 입력을 추가한다.
- [ProductionScopeImporter](../architecture-tests/src/test/kotlin/com/exchange/architecture/support/ProductionScopeImporter.kt): 운영 파일 목록/읽기 결과를 대조하고 내부 참조 정의가 운영 출력 또는 검증된 비운영 목적지에 없으면 `UNRESOLVED_PROJECT_TYPE`으로 거절한다.
- [기존 Gradle 수집](../architecture-tests/gradle/project-dependencies.gradle.kts): main compile/runtime의 구성 상속에서 ProjectDependency만 기록한다. 기존 형식을 보존하며 추가 `isolation-inputs.gradle.kts`에서 외부 좌표와 fixture 선택 정보를 전달한다. 일반 main과 fixture가 같은 프로젝트를 가리키면 ARCH-02에는 방향 근거를 한 번만 전달하고 ARCH-08에는 선택 차이를 보존한다.
- [ModuleDependencyDirection](../architecture-tests/src/test/kotlin/com/exchange/architecture/rules/ModuleDependencyDirection.kt): Gradle 비운영 목적지는 ARCH-02 평가에서 제외한다. 확인된 비운영 목적지는 바이트코드 방향 검사에서도 P04에 맡기고, 미확인 내부 타입은 계속 준비 오류다.
- [ProductionArchitectureTest](../architecture-tests/src/test/kotlin/com/exchange/architecture/ProductionArchitectureTest.kt): 이번에 독립 P04를 추가했다. 기존 P01·P02·P03도 검증된 비운영 목록을 함께 준비한다.

### 구현 배치와 재사용

아래 파일을 구현했다. `rules/ProductionDependencyIsolation.kt`에서 ARCH-08 판정/진단, `support/NonProductionTargets.kt`에서 비운영 출력의 소속 자료를 맡긴다. 계약 예제는 `ProductionDependencyIsolationTest`, 실제 적용은 기존 테스트 클래스의 독립 **P04**로 나눈다. 별도 검사 프레임워크나 실행 앱은 만들지 않는다.

`ProjectDependencies`의 현재 ARCH02/1 입력은 유지하고, 같은 Gradle 수집 경로에서 ARCH-08용 추가 정보(외부 좌표·fixture 선택·대상 구성·출력 소속)를 전달한다. 양쪽이 공유하는 구성/등록 검증은 중복 판정이 생기지 않는 범위에서 재사용한다. 기존 ARCH-02 사례와 진단이 바뀌면 회귀로 확인한다. 임의로 모든 의존을 해석된 전이 목록으로 교체하지 않는다.

### 출력 소속과 읽기 실패

- Gradle이 발견한 프로젝트/소스셋 전체의 메타데이터에서 기대 목록을 만든다. 실제 전달된 목록과 대조한다. 각 기록은 프로젝트 경로·소스셋·컴파일 출력 경로를 보존한다. 새 소스셋의 등록 누락을 기존 목록만으로 검사하지 않는다.
- 비운영 출력의 기존 `.class` 파일은 이름과 원래 소속을 확인하는 보조 목록으로만 읽는다. ArchUnit의 운영 클래스 집합이나 역할 집합에 섞지 않는다. 클래스 파일 이름 추출·경로 정규화 방식은 기존 수집기와 맞춘다.
- 출력 경로 기록 자체가 없는 경우와, 정상 등록됐지만 아직 컴파일되지 않아 디렉터리가 없는 경우는 다르다. 참조하지 않는 test/JMH 출력이 비어 있거나 미생성인 것은 허용하고 상태를 보고한다. 모든 테스트/JMH 컴파일을 검사 선행 조건으로 추가하지 않는다.
- 운영 참조의 실제 정의를 보조 목록으로 확인하면 비운영 목적지로 판정한다. 파일을 못 읽거나 필요한 내부 참조 정의를 찾지 못하면 준비 실패다. 이름이 `Helper`여도 실제 test 출력이면 금지하고, 이름이 `TestValue`여도 main의 정상 값이면 금지하지 않는다.
- 운영과 비운영 출력 사이에 같은 타입 이름이 충돌하여 참조 목적지 소속을 유일하게 정할 수 없으면 준비 실패다. 경로 별칭만 다른 동일 파일은 정규화한다. 깨진 클래스 파일·소속 모순·금지 출력의 운영 혼입은 실패를 유지한다.
- **기존 누락 검사와 연결:** 사전에 검증된 비운영 목적지의 정확한 타입 이름만 별도 인식한다. 그 참조는 P04의 ARCH-08 위반으로 보내고 P02의 운영 모듈 방향 대상으로 세지 않는다. 이름 접두사 전체를 내부 누락 검사에서 빼거나 `UNRESOLVED_PROJECT_TYPE` 오류를 나중에 문자열로 지우지 않는다. 확인되지 않은 내부 참조는 계속 실패시킨다. 보조 자료가 잘못되면 기존 규칙에도 불완전한 면제 목록을 전달하지 않는다.
- 소스셋 목록·경로 및 읽은 클래스 파일은 Gradle 작업 입력으로 추적한다. 파일 생성/삭제·내용 변경 시 이전 검사 결과를 재사용하지 않아야 한다. 같은 빌드에서 출력 생산 작업도 선택되면 `mustRunAfter`로 먼저 끝내고 읽는다. 이 순서 제약은 독립 검사에 그 컴파일을 추가하지 않는다. 경로의 존재 여부나 파일 개수만 입력으로 삼지 않는다.

보조 목록에 없는 외부 네임스페이스의 임의 복사본/파일 의존까지 자동으로 프로젝트 테스트 코드라고 추정하지 않는다. 현재 프로젝트 내부 접두사 `com.exchange.core.`·`com.exchange.architecture.`를 바꿀 때는 수집 정책도 갱신한다. 원본 출력 밖으로 복사·재포장된 임의 테스트 코드는 전수 탐지 보장 밖이다.

### Gradle 선언의 세부 경계

- 기존 두 main 구성의 hierarchy를 재사용한다. `implementation`, `api`, `compileOnly`, `runtimeOnly`, main이 상속한 사용자 구성과 지연 선언을 포함한다. 순수 테스트 구성은 main에 연결되지 않으면 제외한다.
- 프로젝트 경로를 끝 이름으로 축약하지 않는다. 미등록 프로젝트·구성 누락/중복·손상된 전달 형식은 준비 실패다. 외부 의존의 필수 group/name 누락도 조용히 건너뛰지 않는다.
- `testFixtures(project(...))`와 외부 모듈의 명시적인 test-fixtures 선택은 일반 main 의존과 구분한다. capability/targetConfiguration/명시적 artifact 및 attribute 선택 근거를 보존한다. 선택 속성은 소비자 main compile/runtime 구성의 속성에 개별 의존 속성을 덮어쓴 유효 값을 사용한다. 의존을 선언한 부모 구성의 속성을 상속된 선택 속성이라고 가정하지 않는다. 알려진 일반 JVM 운영 속성 외의 명시적 프로젝트 선택은 미지원으로 거절하며, 실제 Gradle 예제로 구성/의존 수준의 사용자 속성과 정상 java-api 우선 선택을 구분한다. 보고에는 두 원본과 유효 속성을 보존한다. 표준 fixture 선택을 정확히 판별하는 API는 Gradle 9.5.1 실제 모델로 확인한다. 이름에 test가 들어간 사용자 구성은 자동으로 fixture라고 단정하지 않는다.
- 현재 코드에 없는 임의 사용자 variant·파일 의존·composite/included build·dependency substitution 전체의 지원은 약속하지 않는다. 지원하지 않는 명시적 project variant 선택이 발견되면 준수라고 표시하지 않고 미지원 선택의 준비 실패로 남긴다. 일반 운영 variant와 명시한 표준 test-fixtures는 수용 사례에서 구분한다.
- 지연 기본 의존은 해석 전후 차이와 명시 선언 우선 사례를 실제 Gradle로 확인한다. 강제 해석을 통해 없던 선언을 새로 만든 결과나, 아직 해석되지 않은 상태를 완전한 런타임 의존 감사라고 주장하지 않는다. 전이 의존·BOM·constraint·빌드 플러그인·annotation processor 전체 감사는 제외한다.

Gradle 공식 문서는 [test fixture의 소스셋·별도 선택](https://docs.gradle.org/current/userguide/java_testing.html#sec:java_test_fixtures)과 [ModuleDependency의 선택 정보](https://docs.gradle.org/current/javadoc/org/gradle/api/artifacts/ModuleDependency.html)를 설명한다. 조회된 온라인 문서는 9.8.0이며, 저장소 wrapper는 9.5.1이다. 로컬 9.5.1의 `ModuleDependency.getCapabilitySelectors`·`getRequestedCapabilities`·`getTargetConfiguration` 존재는 javap로 확인했다. 구현 중 실제 9.5.1 프로젝트에서 일반 의존과 프로젝트/외부 testFixtures의 capability 차이를 실행 확인했다. 실제 스크립트를 쓰는 `IsolationGradleWiringTest`가 회귀 근거다.

</details>

## 정상·위반·누락 수용 사례

아래 번호는 명세 연결용이며 테스트 개수/실행 결과가 아니다. 위반 예제는 정확한 위반을 검출해야 테스트가 통과하고, 실제 운영 위반은 P04를 실패시킨다. 기대값은 이 표와 별도 예제에서 정하며 검사기의 금지 목록을 그대로 복사하지 않는다.

| ID | 입력 | 기대값과 근거 |
| --- | --- | --- |
| NP-01 정상 방향 | 운영→운영 값, test/JMH→운영 엔진, 같은 패키지의 main 값 | ARCH-08 위반 0. 비운영은 출발점 제외; 다른 규칙의 허용까지 뜻하지 않음 |
| NP-02 프로젝트 테스트 참조 | 운영→다른/같은 모듈 test 도우미 또는 benchmark 출력 타입 | 출발 타입·목적지 모듈/소스셋을 담은 정확한 위반. 이름·패키지 대신 출력 소속 |
| NP-03 외부 도구 참조 | 운영의 JUnit 어노테이션, Kotlin Test 호출, Testcontainers 필드, JMH 타입, ArchUnit 타입, 명시 Spring 테스트 API | 해당 타입의 ARCH-08 위반. JDK/Kotlin 일반 타입·운영 Spring/Jackson은 ARCH-08 정상 |
| NP-04 참조 형태 | 인자·반환·배열/제네릭·상속·어노테이션·본문 호출·람다/파일 파사드·메서드 참조 | 실제 바이트코드에 남은 직접 의존을 놓치지 않음. 없어진 표현을 탐지했다고 주장하지 않음 |
| NP-05 비운영 프로젝트 선언 | 코드 사용 없이 main에 architecture-tests/benchmark 프로젝트 의존 추가 | Gradle 근거의 위반. compileOnly/runtimeOnly/상속 구성 각각 확인 |
| NP-06 외부 도구 선언 | 코드 사용 없이 main에 금지 좌표 추가; 버전만 다르게 추가 | 동일 정책 위반. 일반 kotlin-stdlib/운영 starter·버전 제약/BOM 대조는 위반 아님 |
| NP-07 테스트 전용 구성 | testImplementation/testRuntimeOnly에서 같은 도구/fixture 사용 | 위반 0. 단 main이 그 구성을 상속하면 위반 |
| NP-08 fixture 선택 | 운영→허용 운영 프로젝트의 testFixtures; 일반 main 의존 대조; 외부 test-fixtures 선택 | fixture 선택만 위반. 목적지 프로젝트가 운영이라고 통과시키지 않음 |
| NP-09 빈 값과 누락 | 의존 0인 main 구성 vs 기록 누락; 미생성 비운영 출력 vs 출력 메타데이터 누락 | 전자는 정상, 후자는 준비 실패. 운영 입력이 비면 계속 준비 실패 |
| NP-10 소속/정의 실패 | 새 미등록 프로젝트, 미해석 내부 참조, 실제 필요한 비운영 정의 누락, 손상 클래스, 중복 소속 | 전체 미평가·원인 표시·최종 위반 목록 비움. 알려진 비운영만 정확히 구분 |
| NP-11 기존 수집 경계 | 운영 출력에 테스트 파일/금지 상위 폴더 혼입; 역할 누락; 미등록 내부 타입 | 기존 준비 실패 유지. 새 ARCH-08 연결이 예외 통로가 되지 않음 |
| NP-12 같은 이름의 반대 사례 | main의 TestValue, test의 Helper, 경로 별칭, 운영/비운영 동일 타입 소속 충돌 | 이름만으로 오탐 금지; 실제 test 소속 위반; 별칭 중복 정규화; 모호한 소속은 실패 |
| NP-13 보고/결합 | 코드·Gradle 위반 동시 존재, 같은 선언의 compile/runtime 노출과 서로 다른 선택 근거, 입력 순서 반전 | 두 근거 보존·동일 선언 중복 제거·안정된 정렬. 한 입력 준비 실패 시 전체 미평가 |
| NP-14 실제 Gradle 연결 | 선언/fixture·소비자 구성 속성 선택, 소스셋·클래스 내용/존재 변경, 지연 의존 해석 전후 | 실제 수집기 출력과 작업 입력 변경을 확인. 불변 입력은 재사용 가능, 변경은 재평가 |
| NP-15 작업 독립성 | 깨끗한 최소 빌드와 test/JMH 출력이 있는 빌드; 독립 명령 dry-run | 정상 입력의 판정 일관성. 다른 제품 test·JMH 실행·서버/DB/Docker를 추가 선행하지 않음 |
| NP-16 P04 운영 적용 | 현재 등록된 운영 전체의 코드+Gradle 입력 | 준비 오류 0·위반 0을 목표로 실제 확인. 수/내용은 실행에서 기록하며 이번 문서에 추정 통과 수를 쓰지 않음 |

NP-14는 테스트용 문자열로 Gradle 출력을 흉내 낸 결과만으로 끝내지 않는다. NP-04는 대표 실제 Kotlin 컴파일 예제를 사용하고 직접 참조가 존재하는지와 최종 진단을 함께 확인한다. 모든 JVM 생성 표현의 지원을 뜻하지 않는다.

## 작은 구현 순서와 기술 확인

| 단위 | 사용자가 확인할 작은 결과 | 검증 입력 |
| --- | --- | --- |
| 1. 자료 구분 | 운영 클래스와 비운영 목적지 자료를 섞지 않고, 알려진 비운영 참조와 진짜 누락을 구분 | NP-02, 09–12, 15 |
| 2. 코드 검사 | 정상 값은 통과하고 테스트/JMH·명시 도구 참조는 자리와 이유를 보고 | NP-01–04, 12–13 |
| 3. 선언 검사 | 코드에 쓰지 않은 main 테스트 의존·fixture 선택도 거절, 테스트 구성은 허용 | NP-05–08, 13–14 |
| 4. 운영 적용 | 독립 P04와 기존 check/build 연결, 이전 규칙 회귀·보고 확인 | NP-15–16 + ARCH-01·02·06 |

각 단위에서 테스트 작성 → 기대값 검토 → 구현 → 실행 검증을 이어간다. 자료 구분에 앞서 필요한 작은 기술 확인은 **실제 Gradle 9.5.1에서 일반 project와 testFixtures(project)의 선택 정보가 구별되는가**다. 성공 기준은 두 선언의 원래 프로젝트 경로를 유지하면서 fixture 선택만 식별하는 것. 보조 출력 입력 추적은 파일 생성/삭제와 내용만 바꾼 경우 모두 작업 재평가되는지가 성공 기준이다. 이 실험과 실제 Gradle 통합 검사를 실행해 표준 fixture의 구분 및 출력 내용/존재 변경 추적을 확인했다. 이름 추측·광범위한 면제로 대신하지 않았다. 일반 코드 참조와 기존 비운영 프로젝트 선언 검사는 이 실험과 독립적으로 명세화돼 있다.

## 이번 PR의 완료 기준과 제외

- [x] NP-01–16에 대응하는 정상·위반·누락 근거와 구현/테스트 위치를 연결한다. 필요한 Red는 기대 결과 불일치여야 하며 컴파일/환경 실패와 구분한다.
- [x] 두 입력을 같은 ARCH-08 계약으로 검사하고 P04는 다른 테스트 실행 순서에 의존하지 않는다. 준비 실패가 정상 통과로 바뀌지 않는다.
- [x] 등록/수집/역할 검사와 ARCH-01·02·06 회귀를 유지한다. 비운영 분류 추가가 미확인 내부 참조를 숨기지 않는다.
- [x] 독립 명령의 정상 실행과 작업 연결을 확인한다. 운영 코드의 고의 위반이나 예외 묵살을 남기지 않는다.
- [x] 실행 커밋·실행/미실행 명령·결과·한계를 남긴다. HTML에서 정상·위반·준비 실패 각 하나를 입력부터 결과까지 설명한다.
- [x] PR·CI·독립 리뷰·통합 결과는 실제 확인된 범위로 기록한다. #19의 ARCH-03/04/05 예제 검증과 후속 티켓을 남긴다.

실행 명령: `./gradlew :architecture-tests:test --no-daemon --console=plain --rerun-tasks`, 작업 연결 확인용 `--dry-run`. 회귀 확인은 `./gradlew build --no-daemon --continue --console=plain`이며 전체 빌드의 기존 Testcontainers/Docker 요구와 독립 구조 검사를 구분한다. HTML/XML 보고서 위치는 기존 `architecture-tests/build/reports/tests/test/index.html`, `architecture-tests/build/test-results/test/`를 유지한다. 구조 검사 재실행, 전체 build, 독립 작업 dry-run을 완료했다. P04 단독 실행도 확인했다. [검증 기록](architecture-08-verification.json)에 명령·집계·원본 코드 해시를 연결했다. 현재 기본 보고서는 보완 후 전체 구조 159개 실행 결과다. 초기 커밋의 156개 및 P04 단독 실행과 이번 결과는 검증 기록에서 구분한다.

제외: 이름·폴더 이동, ARCH-03–05/07, SQL·거래·동시성·실행 순서 변경, CI/브랜치 보호 정책 변경, 모든 전이 라이브러리/파일 의존 감사, 리플렉션·문자열 로딩·서비스 로딩·재포장 코드의 전수 추적, 테스트 실행이나 테스트 품질의 증명. 기존 일반 라이브러리·Kotlin/JDK 전체를 금지하지 않는다.

## 합의와 구현 인계

- **합의:** 외부 테스트 도구도 현재 사용에 근거한 명시 정책으로 포함한다. 테스트/벤치마크의 정상 사용은 유지한다.
- **반영한 구조:** 보조 목적지 자료·추가 Gradle 정보·독립 P04와 네 구현 단위. 전체 제품이나 #19를 다시 설계하지 않았다.
- **확인한 기술:** Gradle 9.5.1의 실제 fixture 선택, 소스셋/파일 내용/존재 변경에 따른 재실행, 지연 기본 의존의 해석 전후 차이와 명시 선언 우선. 수집이 완전한 런타임 의존 감사라고 확대하지 않는다.
- **사실 확인:** 병합 통합 커밋 db26dfc, 기존 코드·테스트·빌드의 현재 책임, 로컬 API 선언. 기존 통합 CI도 성공 확인했지만 ARCH-08 통과 증거는 아니다.
- **진행 상태:** 사용자 구현 요청에 따라 테스트 작성·기대값 검토·구현·검증과 HTML 설명을 완료했다. PR #29의 소비자 구성 속성 누락을 보완하고 회귀 검증 근거를 갱신했다. 원격 CI·독립 리뷰·병합의 최신 상태는 PR에서 확인한다. 원격 이슈/보드 상태는 변경하지 않았다.

## 수용 사례와 실제 근거 연결

| 명세 | 구현·테스트 근거 | 확인한 경계 |
| --- | --- | --- |
| NP-01 | ProductionDependencyIsolationTest의 TestValue·운영 Spring 허용, NonProductionTargets 및 P04 | main만 출발점이며 비운영은 목적지 목록 |
| NP-02 | 같은 테스트의 Helper 소속·벤치마크 소속 사례 | 출력의 실제 소속으로 판정 |
| NP-03–04 | 같은 테스트의 실제 외부 도구 및 상속·배열·제네릭·파일 파사드·생성 클래스 사례 | 실제 컴파일된 직접 의존과 위반을 대조 |
| NP-05–08 | IsolationDependencyContractTest, IsolationGradleWiringTest | main compile/runtime·상속·fixture 선택·BOM/constraint와 테스트 전용 구성 구분 |
| NP-09–10 | NonProductionTargetsTest, IsolationDependencyContractTest, 기존 ModuleRegistrationContractTest | 빈 값·미생성과 누락·손상·등록 실패 구분 |
| NP-11–12 | ImportScopeContractTest 전체 회귀, NonProductionTargetsTest, ProductionDependencyIsolationTest | 기존 오염·역할 누락 검사 유지, 정확한 이름만 인식, 소속 충돌 거절 |
| NP-13 | ProductionDependencyIsolationTest의 결합 사례, IsolationDependencyContractTest의 역순·중복 근거 | 두 근거 보존, 정렬, 준비 실패 시 최종 위반 목록 비움 |
| NP-14 | IsolationGradleWiringTest 7개와 기존 GradleDependencyWiringTest 4개 | 실제 Gradle, 소비자 속성 및 개별 의존 우선, 속성 변경 재수집, 파일 생성/내용/삭제, 지연 선언과 명시 선언 우선 |
| NP-15 | 최소 Gradle 통합 예제의 미생성/빈/실제 출력, 독립 명령 dry-run | 다른 제품 test/JMH 컴파일·실행 선행 없음 |
| NP-16 | ProductionArchitectureTest.P04 | 운영 6개 모듈·113개 클래스, main 구성 12개에 적용 |

구현은 `ProductionDependencyIsolation`, `TestToolPolicy`, `NonProductionTargets`, `IsolationInputs`, `isolation-inputs.gradle.kts`에 연결된다. ARCH-02/08의 main 구성 누락 기준은 `DependencyInputValidation`에서 공유한다. 실행 기록은 `architecture-08-verification.json`, 사람이 읽는 정상·위반·준비 실패 흐름은 `architecture-08-review.md`에 남긴다.

<!-- ARCH06_HISTORY_START -->

# 구조 검사 명세 — #19 · ARCH-06 상세 설계

대상: [#19 공통 구조 검사 기반 구현 및 명세 v1 적용](https://github.com/0Chord/coin-exchange/issues/19). 설계 기준: 통합 브랜치 `feature/phase-2/integration`의 **`d31e0fc0592a8422f8dc4801c5d17b2825a2d48e`**, [PR #27](https://github.com/0Chord/coin-exchange/pull/27) 병합 후 상태. 확인일: 2026-09-26.

합의한 상세 설계로 구현했다. 앞선 누락 두 건과 후속 P3(타입 변수 선언 범위 혼동)을 보완했다. 상위 인터페이스 static 제외 합의도 적용했다. 공개 inner의 바깥 타입 변수 누락도 보완했다. **구조 129개 통과, 전체 build 성공**. 변경 없는 제품 테스트는 기존 통과 결과를 UP-TO-DATE로 재사용했다. ARCH-06 로컬 실행과 PR·CI·독립 리뷰·사람의 코드 검토 상태는 구분한다. [실제 구현 흐름과 실행 근거](architecture-06-review.md)를 함께 본다. ARCH-01·02 완료 기록은 이 파일 뒤쪽에 보존한다.

## ARCH-06 · 먼저 읽을 핵심

**“저장·발행을 요청할 때 DB나 Spring 타입까지 알아야 하는가?”를 검사한다.** 포트는 애플리케이션이 외부 작업을 요청하는 인터페이스다. 이 인터페이스의 인자·반환값 등에 기술이 새어 나오면 실패시킨다.

| 예 | 추천하는 결과 | 이유 |
| --- | --- | --- |
| `reserve(...): Balance` | 허용 | 호출자는 도메인의 잔고 값만 받는다. |
| `append(events: List<MatchingEvent>)` | 허용 | 목록 안의 값도 도메인 이벤트다. |
| 포트가 `Connection`이나 `List<MatchingEventEntity>`를 반환 | ARCH-06 위반 | 호출자가 DB 연결이나 영속 모델을 알아야 한다. 목록으로 감싸도 같다. |
| `JpaMatchingEventStore` 내부에서 엔티티·Spring Data 사용 | ARCH-06 검사 밖 | 저장 구현이 기술을 사용하는 것은 의도한 설계다. |

흐름은 **등록된 포트 찾기 → 외부에 드러나는 타입 읽기 → 금지 타입과 비교 → 통과·위반·준비 실패 보고**다. DB에 연결하거나 포트 메서드를 실행하지 않는다.

## 확인한 코드와 유지할 계약

| 구분 | 사실·합의·추천안 |
| --- | --- |
| 확인한 사실 | `ProductionScope.roles.externalPorts`에 아래 5개 인터페이스가 등록돼 있다. 현재 선언은 도메인 값·이벤트·목록·Unit을 사용한다. P03에서도 이 5개 포트·공개 계약 11개에 같은 규칙을 적용해 준비 오류·위반 0건을 확인했다. |
| 기존 합의 | 도메인에 포트 선언을 둘 수 있다. 순수 도메인의 실제 포트 호출은 ARCH-01, 모듈 방향은 ARCH-02가 검사한다. |
| 유지할 구현 | `UPDATE … RETURNING`, DB 원자적 갱신, 불변 객체 반환, 주문장·실행기, HTTP 계약과 폴더 배치를 변경하지 않는다. |
| 현재 구현 | 기존 수집기와 명시적 포트 등록을 재사용한다. 포트 계약만 검사하고, 영속 타입은 등록과 실제 JPA 표식으로 식별한다. |
| 실행으로 확인한 범위 | Kotlin 프로퍼티·제네릭·중첩 계약, Java 와일드카드·상한·브리지, 내부/외부 상위 계약의 누락과 허용 사례를 실행했다. 모든 JVM 표현의 지원을 뜻하지 않는다. |

| 현재 대상 | 실제 선언·소속 | 확인한 요청과 결과 |
| --- | --- | --- |
| `OrderReservationStore` | `domain-order` · `com.exchange.core.order` | 예약 생성·조회·갱신. `OrderReservation`, 식별자, nullable 조회 결과 |
| `BalanceStore` | `domain-ledger` · `com.exchange.core.ledger` | reserve/release/consumeHold/credit. `Amount`·식별자를 받고 `Balance` 반환 |
| `LedgerTransactionStore` | `domain-ledger` · `com.exchange.core.ledger` | 검증된 `LedgerTransaction` 추가 |
| `MatchingEventStore` | `app-api` · `com.exchange.core.api.matching.persistence` | `List<MatchingEvent>` 저장 |
| `MatchingEventPublisher` | `app-api` · `com.exchange.core.api.matching.publish` | `List<MatchingEvent>` 발행 |

실제 정의: [포트 등록](../architecture-tests/src/test/kotlin/com/exchange/architecture/support/ProductionScope.kt), [잔고 포트](../app-api/src/main/kotlin/com/exchange/core/api/ledger/application/port/BalanceStore.kt), [매칭 저장 포트](https://github.com/0Chord/coin-exchange/blob/525a8cdc5861441fdfec50441e000755e36a1eea/app-api/src/main/kotlin/com/exchange/core/api/matching/persistence/MatchingEventStore.kt), [JPA 저장 구현](https://github.com/0Chord/coin-exchange/blob/525a8cdc5861441fdfec50441e000755e36a1eea/app-api/src/main/kotlin/com/exchange/core/api/matching/persistence/JpaMatchingEventStore.kt), [Spring Data 인터페이스](https://github.com/0Chord/coin-exchange/blob/525a8cdc5861441fdfec50441e000755e36a1eea/app-api/src/main/kotlin/com/exchange/core/api/matching/persistence/MatchingEventRepository.kt).

`MatchingEventRepository : JpaRepository<MatchingEventEntity, Long>`는 저장 구현 내부의 기술 도구다. 이름에 Repository가 붙었다고 외부 포트로 등록하지 않는다. 반대로 `MatchingEventStore`는 지금 `persistence` 패키지에 있지만 포트다. 패키지 이름으로 일괄 제외하면 이 대상을 놓친다.

## 허용·금지와 검사 범위

**포트의 공개 계약에 나타난 타입**을 검사한다. 함수 본문 전체의 의존을 읽는 ARCH-01 규칙을 그대로 포트에 적용하지 않는다.

| 검사하는 자리 | 경계 |
| --- | --- |
| 인자·반환값 | 선언한 공개 메서드와 상속받아 제공하는 메서드. 상위 인터페이스의 static은 제외하고, 검사 대상 자신의 static과 상속한 일반/default 메서드는 포함한다. Kotlin의 `val`/`var`도 getter·setter 계약으로 검사 |
| 공개 필드·상속 선언 | 노출된 필드와 상위 인터페이스 타입. 내부 공통 인터페이스의 계약까지 읽는다. |
| 타입 안의 타입 | `List<Entity>`, `Map<String, List<Entity>>`, 배열 원소, 와일드카드의 상·하한, 타입 변수의 모든 상한, 상속 선언의 타입 인자, `Owner<Connection>.Member<String>`의 소유 타입 인자. `List`만 보고 멈추지 않는다. |
| 직접 붙은 기술 어노테이션·선언 예외 | 포트·검사 대상 멤버·인자에 바이트코드로 남은 기술 어노테이션 및 throws 타입. 주석의 `@throws` 문장은 분석하지 않는다. |

초기 금지 정책은 다음으로 명시한다. **이 목록 밖의 모든 외부 라이브러리가 안전하다는 인증은 아니다.** 새 기술 도입 시 정책·반대 사례를 같이 검토한다.

- **기존 기술 목록 재사용:** `DomainTechnologyIndependence`에 있는 Spring, Jakarta/Javax Persistence, JDBC, HTTP·명시적 네트워크 I/O, Kafka·PostgreSQL·Hibernate 타입 판정. `java.*`나 `kotlin.*` 전체를 막지 않는다.
- **ARCH-06 추가 추천:** 계약에 붙는 `jakarta.transaction.*`·`javax.transaction.*`, 현재 저장 구현의 직렬화 도구인 `tools.jackson.databind.ObjectMapper` 노출도 금지한다. 기존 ARCH-01의 금지 범위까지 함께 확대하지 않는다.
- **영속 타입:** 현재 `com.exchange.core.api.matching.persistence.MatchingEventEntity`를 명시적으로 등록한다. 운영 출력의 `jakarta.persistence`/`javax.persistence`의 `Entity`, `Embeddable`, `MappedSuperclass` 표식이 붙은 타입도 모은다. 새 JPA 타입을 기존 명단 밖이라고 통과시키지 않는다. 등록한 타입의 정의가 없으면 준비 오류다. 비-JPA 영속 모델은 역할을 검토하여 등록한다.
- **허용 반대 사례:** `Balance`, `MatchingEvent`, `String`, 숫자·식별자, `List`/`Map`, `URI`, `Instant`, `Unit`, nullable. `CompletableFuture<Balance>` 자체는 이번 금지 목록에 없고, `CompletableFuture<Entity>`의 Entity는 위반이다. 이는 비동기 API의 설계 적합성을 승인하는 뜻이 아니다.

`Balance`를 만났다고 그 객체의 모든 필드와 호출을 끝없이 따라가지 않는다. **시그니처의 제네릭 내부는 탐색하지만 임의 DTO 내부의 객체 그래프는 펼치지 않는다.** 따라서 `Any`, raw collection, 사용자 DTO에 감춘 영속 객체, 런타임 실제 반환값은 이 규칙만으로 보장하지 못한다. 의미 리뷰·도메인 검사와 구분한다.

## 입력 → 판단 → 통과·실패 보고

1. **입력 준비:** 기존 Gradle 경로로 운영 main 출력을 수집하고 모듈 등록·읽기·역할 오류를 확인한다. 도메인만 읽지 않고 `app-api`의 두 포트도 포함한다.
2. **대상 확인:** 등록된 포트 루트가 모두 실제 인터페이스인지 확인한다. 비어 있는 등록, 사라진 포트, 정의가 없는 영속 타입, 분석에 필요한 상위 계약 누락은 `ARCH-06 미평가 / 준비 실패`다. 읽힌 일부만 통과시키지 않는다.
3. **계약 추출:** 각 포트가 노출하는 멤버와 상위 계약의 타입을 읽고, 배열·제네릭·타입 상한 안쪽을 펼친다. 타입 변수는 선언 범위를 보존한다. 공개 inner 클래스가 사용하는 바깥 변수는 실제 포함 관계를 따라 바깥부터 해석하며, static 중첩에서는 그 탐색을 끊는다. 필요한 바깥 정의가 없으면 준비 실패로 처리한다. 클래스의 `U extends T`를 메서드의 같은 이름 T로 재해석하지 않으며, 메서드가 직접 선언한 T는 그 메서드의 상한을 따른다. 순환하는 제네릭·반복 상속은 재방문을 제한한다. 어떤 루트 포트의 어떤 선언에서 노출됐는지 보존한다.
4. **판단:** 기술 정책 또는 영속 타입에 해당하면 그 노출을 위반으로 기록한다. 기술 타입의 전체 클래스 정의가 없어도 이름으로 금지 여부가 확실하면 위반을 낼 수 있다. 반대로 상위 계약을 읽어야 하는데 그 정의가 불완전하면 추측하지 않고 미평가한다.
5. **보고:** 준비 오류가 없을 때만 위반 0건을 통과로 판정한다. 위반이 있으면 실제 운영 준수 테스트를 실패시킨다. 원본 소스의 행 정보가 없으면 `행 정보 없음`으로 표시한다.

| 결과 | 보여줄 정보 |
| --- | --- |
| 준비 실패 | 문제 단계·포트/타입·이유, `ARCH-06 미평가`. API 해석 불가능과 실제 규칙 위반을 구분 |
| 규칙 위반 | `ARCH-06`, 포트의 실제 모듈·전체 이름, 멤버/상위 선언, 노출 자리, 금지 타입·이유, 가능한 파일·행, 이 명세 링크 |
| 통과 | 검사한 포트 이름·수, 읽은 계약 수, 위반 0건, 제외 범위. 빈 목록을 정상 결과로 표시하지 않음 |

가상 진단 예: “`MatchingEventStore.load` 반환값 `List<MatchingEventEntity>`에 영속 타입이 노출됐습니다. 호출자에게 도메인 값을 반환하도록 계약을 확인하세요.” 현재 코드에 `load`가 있거나 이 위반을 발견했다는 뜻은 아니다.

중복 제거 단위는 **루트 포트 + 선언 멤버 + 노출 자리 + 금지 타입**으로 잡는다. 상속 선언과 메서드처럼 서로 다른 경로는 남기고, 동일 경로를 여러 번 탐색한 결과만 합친다. 보고 순서는 입력 순서와 무관해야 한다.

<details markdown="1">
<summary>구현 담당자를 위한 재사용·Kotlin 경계</summary>

### 기존 기반을 재사용하는 방법

| 기존 부분 | 연결할 책임 |
| --- | --- |
| `ModuleRegistration` / `ProductionScopeImporter` | 기존 등록·운영 출력·누락 검사 유지. 별도 패키지 검색 수집기를 만들지 않음 |
| `ProductionScope` / `RoleClassifier` | `externalPorts`의 명시적 루트를 기준으로 검사. 분류 과정의 생성 중첩 타입을 모두 새 포트로 세지 않음. 영속 타입 등록 추가 |
| `DomainTechnologyIndependence` | 기술 타입 판정 목록만 공통 보조 객체로 추출했다. ARCH-01의 호출 검사·선택 범위·기대 결과는 그대로 유지 |
| `rules/PortContractIndependence.kt` / `PortContractReader.kt` | 포트 계약 수집·타입 판정·진단을 담당한다. 운영과 예제에서 동일 함수를 사용 |
| `PortContractRuleTest.kt`, `fixtures/portcontracts/` | 정상·위반·준비 실패의 독립 예제. 전용 테스트 소스 안에 두어 운영 출력과 구분 |
| `ProductionArchitectureTest` | 독립된 P03 진입점. 매번 준비 조건을 확인하고 실제 포트에 ARCH-06 적용. P01·P02 실행 순서에 의존하지 않음 |

예제 컴파일에 JDBC·트랜잭션·직렬화 라이브러리가 추가로 필요하면 기존 버전 관리에 맞춰 `architecture-tests`의 테스트 의존성에만 넣는다. 가짜 외부 패키지 클래스로 실제 라이브러리와 같은 검증이라고 주장하지 않는다. 새 프레임워크나 버전 업그레이드는 필요하지 않다.

현재 포트 루트는 모두 인터페이스다. 새 루트가 클래스이거나 계약이 전혀 읽히지 않으면 검사 준비 문제로 보고한다. 계약 추출은 public 멤버, 상위 인터페이스와 그 public 계약을 대상으로 한다. public 중첩 타입·companion에 노출된 계약도 포함하되 바이트코드의 포함 관계·접근 수준으로 찾는다. 이름에 `$`가 있다는 이유로 제외하지 않는다. private 메서드 본문·생성자·저장 구현체의 추가 메서드는 포트 계약으로 합치지 않는다.

상속된 제네릭은 `Store<T>`의 선언과 `Store<Entity>`의 실제 타입 인자 양쪽을 읽는다. 제한 없는 `T`/`Any`의 런타임 타입을 추측하지 않는다. 내부 상위 인터페이스의 정의가 없는 경우 기존 내부 누락 검사를 유지한다. 외부 상위 계약은 분석에 필요한 바이트코드 해석 상태를 확인하고, 해석할 수 없으면 준비 문제를 보고한다. 이미 금지된 기술 상위 타입의 내부 API 전체까지 펼칠 필요는 없다.

Kotlin getter/setter·브리지·default helper는 실제로 노출하는 시그니처를 기준으로 다룬다. 함수 본문의 호출·지역 변수는 제외한다. Kotlin metadata만 남는 프로퍼티 어노테이션, SOURCE 보존 어노테이션, 타입 별칭 이름, 모든 JVM 생성 형태를 자동 복원한다고 약속하지 않는다. 어노테이션은 직접 붙은 타입을 검사하며 속성 값·메타어노테이션을 재귀 탐색하지 않는다. 기본 메서드 본문의 외부 호출 또한 이번 ARCH-06의 보장이 아니며 리뷰에서 분리해 표시한다.

ArchUnit 1.4.2의 `JavaType.getAllInvolvedRawTypes`를 재사용하되 소유 타입의 제네릭 인자는 누락될 수 있어 이것만으로 완료 판정하지 않는다. `PortContractBytecode`가 수집된 클래스의 원본 `Signature`를 JDK 25 클래스 파일 API로 읽어 보완한다. 클래스·메서드 타입 변수의 상한과 사용 자리도 연결하고, 순환 상한은 재방문을 제한한다. `toErasure()`만 사용해 제네릭 내부 타입을 잃지 않는다. 로컬 JAR에서 해당 API와 멤버/타입 변수 API의 존재를 확인했다. 현재 Kotlin/Java 예제의 탐지·누락·한계는 PortContractRuleTest에서 실행 검증했다. [버전 고정 JavaType 공식 API](https://javadoc.io/static/com.tngtech.archunit/archunit/1.4.2/com/tngtech/archunit/core/domain/JavaType.html).

공개 중첩 선언은 원본 `InnerClasses`의 실제 외부 클래스 관계와 public 접근 수준으로 찾는다. 운영 출력에 없는 내부 타입은 준비 실패이고, 외부 타입은 상위 정의와 같은 디렉터리/JAR에서 읽는다. 해당 파일이 없으면 `UNRESOLVED_PORT_CONTRACT`, 원본 파싱·읽기 자체가 실패하면 `CONTRACT_READ_FAILURE`로 미평가한다. 객체 생성·클래스 초기화·메서드 본문 실행은 하지 않는다.

구현 근거: [JDK 25 소유 타입 Signature API](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/classfile/Signature.ClassTypeSig.html), [중첩 선언 속성 API](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/classfile/attribute/InnerClassesAttribute.html).

새 포트의 **의미를 전부 자동 발견하는 기능은 없다.** 도메인의 미분류 인터페이스는 기존 분류기가 막지만, `app-api`의 새 인터페이스가 포트인지는 리뷰와 등록이 필요하다. 새 포트를 등록한 뒤 누락되면 준비 실패해야 한다. 포트 이름·폴더 정리는 #20–21의 범위다.

</details>

## 정상·위반·누락 수용 사례

아래 식별자는 테스트를 연결할 명세 번호다. 테스트 개수나 실행 결과가 아니다. **위반 예제를 잡으면 예제 테스트는 성공하고, 실제 운영 위반을 잡으면 운영 준수 테스트는 실패한다.** 기대값은 아래 계약에서 정하며 구현의 금지 목록을 복사하여 정답을 만들지 않는다.

| 사례 | 입력 | 기대 결과·근거 |
| --- | --- | --- |
| 정상 값 전달 · PORT-01 | 도메인 값·식별자·nullable 반환, `List<MatchingEvent>`, URI/Instant, `CompletableFuture<Balance>` | 위반 0. 일반 값·컨테이너 자체를 기술로 오인하지 않음 |
| 직접 기술 노출 · PORT-02 | 별도 예제로 인자에 JDBC Connection, 반환에 Spring 타입, 공개 필드에 HTTP 클라이언트 | 해당 멤버·자리·기술 타입 위반. 한 자리 예제는 정확히 그 위반만 기대 |
| 영속 객체 노출 · PORT-03 | 등록된 비-JPA 영속 모델 또는 `MatchingEventEntity` 반환 | 해당 영속 타입 위반. 이름·패키지 대신 역할을 사용 |
| 새 JPA 모델 · PORT-04 | 명시 목록에 없는 `@Entity`/`@Embeddable`/`@MappedSuperclass` 타입 노출, 이름만 Entity인 일반 값과 비교 | 표식 있는 타입만 위반. 실제 어노테이션 읽기와 등록 누락 우회를 확인 |
| 목록·배열 내부 · PORT-05 | `List<Entity>`, `Map<String, List<Entity>>`, `Array<Connection>` | 각 예제의 내부 금지 타입을 진단. 바깥 컨테이너만 검사하는 구현을 거절 |
| 프로퍼티 · PORT-06 | `val connection: Connection`, `var entity: Entity` | getter 반환·setter 인자에서 관측된 금지 노출을 보고. Kotlin 실제 컴파일 결과와 연결 |
| 상속 · PORT-07 | 내부 상위 포트에 금지 반환, `Parent<Entity>`, 기술 인터페이스 상속 | 루트 포트와 실제 선언/상속 자리·금지 타입을 보존. 기술 상위 타입은 위반 |
| 제네릭 경계 · PORT-08 | 타입 변수의 여러 상한 중 금지 타입, 와일드카드 상·하한, 순환 상한의 정상 예 | 금지 경계만 위반. 반복 탐색 종료. Kotlin이 만들지 않는 모양은 작은 Java 예제로 확인하고 구분 |
| 선언 범위 · PORT-08 | 클래스 `U extends T`와 메서드의 같은 이름 T; 이름을 V로 바꾼 대조; 메서드 V가 클래스 U를 상한으로 사용; 클래스 정상·메서드만 기술 상한 | 클래스 변수의 의미가 변하지 않아 반환·인자·상한 위치를 빠뜨리지 않음. 메서드 직접 변수에는 클래스 상한을 적용하지 않고, 정상 클래스 반환에 메서드의 기술 상한을 섞지 않음. 정확한 진단 집합·개수 확인 |
| 바깥 변수 · PORT-08/13 | 공개 inner의 바깥 T 반환·인자·필드·메서드 상한, 다단계 중첩/이름 가림, static 경계, 상위 inner를 먼저 읽는 입력, 내부/외부 바깥 정의 누락 | 선언 위치의 의미를 유지해 각 사용 자리 보고. 일반 상한·새 변수는 오탐하지 않음. 바깥 정보만 읽는 것을 새 공개 계약으로 세지 않음. 필요한 정의 누락은 미평가이며 클래스패스 복사본으로 대체하지 않음 |
| 어노테이션·예외 · PORT-09 | 포트·getter·인자에 기술 어노테이션, 선언 예외에 SQLException, 반환에 ObjectMapper | 바이트코드에 남은 해당 노출 위반. KDoc·메타데이터만의 표현까지 탐지했다고 주장하지 않음 |
| 기술 구현과 분리 · PORT-10 | 정상 포트 + JDBC/Spring Data를 쓰는 구현체·Repository | ARCH-06 위반 0. 구현체 생성자·필드·본문을 포트 계약으로 오인하지 않음 |
| 중첩·기본 메서드 · PORT-11 | public 중첩/companion 및 외부 상위의 public 중첩 계약의 기술 반환, 기본 메서드의 정상 시그니처 + 기술 사용 본문, private 보조 메서드 | 노출 계약만 위반. 본문·private는 제외임을 별도 확인. 브리지·중복 탐색으로 같은 진단을 증식시키지 않음 |
| static 상속 경계 · PORT-11 | 다단계 부모 static·자식 자신의 static·부모 별도 등록·상속한 일반/default 메서드·상위이자 공개 중첩인 타입 | 상위 인터페이스 static을 자식의 진단·계약 수에서 제외. 자신의 static과 일반/default 상속은 유지. 부모 등록 시 부모의 위반으로만 보고. 공개 중첩 타입 자신의 static도 유지하며 방문 순서로 누락하지 않음 |
| 대상 누락 · PORT-12 | 포트 등록 0개, 등록한 포트/영속 타입 정의 제거, 클래스인 포트 루트, 읽힌 계약 없음 | 준비 실패·미평가. 위반 0건 통과가 아님 |
| 해석 실패 · PORT-13 | 기존 수집 오류, 필요한 내부/외부 상위 계약을 해석할 수 없는 입력 | 부분 결과로 통과하지 않음. 기존 누락 테스트는 재사용하고 ARCH-06 진입 연결을 보완 |
| 결과 재현 · PORT-14 | 정상·위반 포트 혼합, 순서 변경, 같은 타입의 서로 다른 노출 자리 | 명세에서 정한 진단 집합과 정확히 일치. 정렬 안정성·파일/행 정보 부재·명세 링크 확인 |
| 실제 전체 적용 · P03 | 최신 운영 출력과 실제 포트·영속 타입 등록 | 등록된 5개가 전부 포함됐음을 확인한 뒤 평가. 실제 P03에서 공개 계약 11개·준비 오류 0·위반 0 확인 |

각 위반 예제는 먼저 **의도한 멤버·타입이 실제 바이트코드 입력에 있는지** 확인한다. 컴파일 실패나 잘못된 예제 수집을 의도한 Red로 세지 않는다. 탐지가 안 되면 위반 사례를 삭제하거나 광범위하게 제외하지 말고 추출 방식·보장 차이를 보고한다.

## 이번 PR의 완료 기준과 제외 범위

- [x] PORT-01–14의 정상·위반·누락 계약을 기대 진단과 대조한다. 예제 전제 확인과 규칙 탐지 결과를 구분한다.
- [x] P03은 현재 5개 포트를 누락 없이 같은 규칙으로 검사한다. 준비 실패·규칙 위반·통과를 구분해 보고한다.
- [x] 기존 ARCH-01·02 회귀를 유지한다. 기술 목록 공통화가 기존 ARCH-01의 범위를 바꾸지 않았는지 확인한다.
- [x] 독립 검사 명령은 서버·DB·Docker 없이 수행되고, 기존 `check`/`build` 경로에도 새 테스트가 포함된다.
- [x] 실제 실행 명령·입력 커밋·변경 파일·결과·미검증 범위를 기록하고, HTML에서 정상·실패 흐름과 근거 코드/테스트를 연결한다.

제외: 저장 어댑터/Repository의 전면 구조 변경, 파일·유즈케이스 이름 이동, SQL·DB 동시성·금액 계산·롤백 검증, 임의 객체 그래프·런타임 값 추적, 새 검사 플랫폼/CI 정책, ARCH-03–05/07/08 구현, #19 전체 완료 처리.

ARCH-06 완료 뒤에도 **#19에는 ARCH-08과 ARCH-03/04/05의 예제 기반 검증이 남는다.** ARCH-03/04/05의 실제 운영 적용은 #20–21 이행과 연결한다. 번호를 건너뛴 것이 해당 규칙을 삭제했다는 뜻이 아니다.

## PR #28 리뷰 보완

`9406277` 독립 재리뷰의 P3도 반영한다. 공개 inner가 바깥 타입 변수를 쓰는 경우, 원본 InnerClasses의 실제 포함 관계를 따라 선언 환경을 연결한다. 자기 변수와 바깥 변수를 구분하고 static 경계에서 중단한다. 반환뿐 아니라 인자·필드·메서드 상한도 같은 해석을 사용한다. 상속 순서에 의존하지 않으며 필요한 내부/외부 바깥 정의 누락은 준비 실패다.

확정 누락 두 건을 회귀 테스트로 재현하고 보완했다. 소유 타입 인자는 반환·인자·필드·타입 변수 상한에서 확인하며 일반 값 반대 사례를 유지한다. 외부 중첩 계약은 디렉터리와 JAR에서 확인하고 내부 출력 누락·외부 파일 누락을 준비 실패로 확인한다.

사용자가 **상위 인터페이스의 static 제외 / 검사 대상 자신의 static 유지**로 확정했다. 일반/default 메서드는 상속 계약으로 계속 검사한다. 부모를 별도 포트로 등록하면 그 부모 자신의 static은 부모 검사에서 보고한다. 기존 공개 중첩 계약의 범위도 유지하므로, 상위로 먼저 방문한 타입이 공개 중첩으로 노출되면 그 타입 자신의 static을 빠뜨리지 않는다. static 클래스 메서드·공개 필드·본문 검사 범위까지 일괄 제외하는 변경은 아니다.

## 작은 구현 순서와 인계

| 작은 단위 | 처음 확인할 결과 | 연결 사례 |
| --- | --- | --- |
| 1. 직접 노출 | 정상 포트는 허용하고 JDBC 인자·영속 반환만 정확히 지적. 기존 수집과 기술 판정 재사용 | PORT-01–04, 10, 12 |
| 2. 숨은 계약 | 목록·프로퍼티·상속 안쪽의 금지 타입도 같은 근거로 보고. 해석 불가와 허용을 구분 | PORT-05–09, 11, 13–14 |
| 3. 실제 적용 | 별도 P03에서 5개 포트를 검사하고 ARCH-01·02 회귀 및 보고 흐름 확인 | P03 + 기존 테스트 |

각 단위는 테스트 작성 → 기대값 검토 → 최소 구현 → 실행 검증 순서로 이어간다. 위반 예제가 이미 올바르게 검출된다면 억지로 구현을 깨서 Red를 만들지 않는다. 2단위의 기술 실험은 실제 Kotlin 생성 형태·상속·제네릭 탐지가 수용 사례와 맞는지 확인하는 것이다. 실패하면 해당 계약이 미충족임을 알리고 보완하며, 조용히 보장을 줄이지 않는다.

후속 실행 예정: `./gradlew :architecture-tests:test --no-daemon --console=plain --rerun-tasks`. 보고서는 `architecture-tests/build/reports/tests/test/index.html` 및 `architecture-tests/build/test-results/test/*.xml`이다. 변경 완료 시 `./gradlew build --no-daemon --console=plain`로 회귀를 확인한다. 전체 빌드에는 기존 Testcontainers 테스트가 있으므로 Docker가 필요하며 독립 구조 검사와 구분한다. **독립 구조 검사와 전체 빌드를 실행해 통과했다.** 최종 집계는 구현 흐름과 검증 기록을 따른다.

사용자가 위 설계를 채택해 구현·검증을 요청했다. 기술 목록 보완·계약 추출 경계는 그대로 적용했다. 구현 파일은 설계의 추천 이름을 사용했으며 PortContractReader로 공개 계약 추출 책임을 분리했다. 리뷰에서 제기된 상위 인터페이스 static 범위는 사용자 합의에 따라 상속 경로에서 제외하도록 확정했다. 브리지 중복 보고 결함은 합의한 진단 키에 맞춰 수정했다.

<!-- ARCH02_HISTORY_START -->

# ARCH-02 · 병합된 설계와 실행 기록

ARCH-02는 [PR #27](https://github.com/0Chord/coin-exchange/pull/27)에서 병합됐다. 아래 구현 당시 기준은 `0f709c30b446e558060416cad6e0389f9f33ad16`이며, 구현 검증 커밋은 `3bf24c1`이다. 당시 구조 검사 81개·전체 테스트 324개 통과 기록을 보존한다. **ARCH-06 실행 결과로 재사용하지 않는다.**

## ARCH-02 · 합의한 계약

**“이 모듈이 다른 모듈을 직접 알아도 되는가?”를 검사한다.** 이미 만든 수집기를 재사용하고, 코드에 남은 참조와 Gradle에 선언한 의존을 각각 같은 허용표에 대조한다. 코드가 아직 사용하지 않는 금지 의존도 잡기 위해 두 입력이 필요하다.

| 구분 | 현재 상태와 구현 계약 |
| --- | --- |
| 확인한 사실 | PR #26에서 전용 `architecture-tests`, 모듈 등록·수집·역할 분류, ARCH-01 및 57개 기존 테스트 사례가 병합됐다. [병합 커밋 CI](https://github.com/0Chord/coin-exchange/actions/runs/36152047034)는 성공이다. ARCH-02 구현 후 기존 사례를 포함한 전체 로컬 빌드도 실행했다. |
| 유지할 합의 | 도메인 모듈의 허용 방향, 포트 선언 허용, 실행기와 순수 규칙 구분, 서버·DB 없이 실행하는 구조 검사. |
| 적용한 입력 연결 | 모든 운영 클래스의 직접 참조와 운영 main의 직접 Gradle 프로젝트 의존을 검사한다. 포트·실행기도 모듈 방향 검사에서 제외하지 않는다. |
| 바꾸지 않을 계약 | Gradle의 전이 의존만으로 위반을 만들지 않는다. 허용된 타입을 사용할 때마다 직접 Gradle 선언을 강제하지 않는다. |
| 이번 산출물 | 기존 수집 기반을 재사용한 ARCH-02 구현·실행 근거·사람을 위한 흐름 리뷰. 아래 로컬 검증 기록 참조. |

읽는 순서: **허용표 → 세 가지 예 → 처리 흐름 → 수용 사례 → 완료 기준**. 모듈은 `domain-order` 같은 Gradle 프로젝트이며, 패키지·폴더 이름과는 다르다.

### 허용·금지 방향과 범위

아래는 다른 **운영 모듈**로 향하는 직접 의존의 전체 허용 목록이다. 표에 없는 운영 모듈 방향은 금지한다. 같은 모듈 안의 클래스 참조는 허용한다. 정책은 현재 코드에서 자동 추론하지 않고 이 표를 기준으로 명시한다.

| 출발 모듈 | 허용하는 대상 모듈 | 대표 금지 방향 |
| --- | --- | --- |
| `domain-common` | 없음 | common → order |
| `domain-fee` | domain-common | fee → order |
| `domain-order` | domain-common, domain-fee | order → matching |
| `domain-ledger` | domain-common | ledger → order |
| `domain-matching` | domain-common, domain-order | matching → fee, ledger |
| `app-api` | 위의 도메인 모듈 5개 | 이 모듈 표에서는 없음. 내부 계층 경계는 별도 검사 |

`app-api` 행은 모듈 경계만 허용한다. 도메인 → app-api는 각 도메인 행에 없으므로 금지한다. 컨트롤러가 도메인·저장 구현을 직접 호출해도 된다는 뜻이 아니다. API/application/infrastructure의 세부 의존은 ARCH-03/04와 #20–21에서 다룬다.

- **코드 검사 원본:** 여섯 운영 모듈의 main 출력에 있는 모든 클래스. 포트·실행기·파일 파사드·관측되는 생성/중첩 클래스도 포함한다. ARCH-01의 순수 도메인 역할 필터를 적용하지 않는다.
- **Gradle 검사 원본:** 같은 여섯 모듈의 main 컴파일·런타임 구성에 직접 선언되거나 상위 구성에서 상속된 `ProjectDependency`. `api`, `implementation`, `compileOnly`, `runtimeOnly` 등을 빠뜨리지 않는다.
- **제외:** 테스트·fixture·JMH를 검사 출발점에 넣지 않는다. 운영 출력에 섞인 경우에는 기존 수집 오류로 거절한다. 외부 라이브러리의 사용 제한은 ARCH-01/06 등의 책임이다.
- **별도 규칙:** 운영 → `architecture-tests`/`benchmark-jmh` 역의존 금지는 ARCH-08의 책임이다. 발견한 비운영 목적지는 입력에서 보존하고 ARCH-02 평가 제외를 표시한다. 미등록 목적지를 비운영으로 추정해 통과시키지는 않는다. 기존 수집기의 내부 타입 누락 오류를 완화하지 않는다.

### 세 가지 예로 보는 경계

| 상황 | ARCH-02의 판단 | 이유 |
| --- | --- | --- |
| 매칭은 주문을 사용하고, 주문이 수수료를 사용한다 | 두 직접 방향 모두 허용 | matching → order와 order → fee가 각각 허용표에 있다. |
| 매칭 코드가 수수료 계산기 타입을 직접 사용한다 | 코드 참조 위반 | 컴파일이 가능해도 matching → fee는 허용표에 없다. |
| app-api가 주문을 통해 전달된 수수료 타입을 직접 사용한다 | 코드 방향 허용 | app-api → fee는 허용된다. 직접 Gradle 선언 여부와 동일한 질문이 아니다. |

현재 `app-api`는 Gradle에 common/order/matching/ledger를 직접 선언하고, 수수료 타입도 코드에서 사용한다. 이번 PR에서 `app-api → fee` 직접 선언을 새로 요구하지 않는다. [현재 Gradle 구성](https://github.com/0Chord/coin-exchange/blob/0f709c30b446e558060416cad6e0389f9f33ad16/app-api/build.gradle.kts), [수수료를 사용하는 주문 제출 코드](https://github.com/0Chord/coin-exchange/blob/0f709c30b446e558060416cad6e0389f9f33ad16/app-api/src/main/kotlin/com/exchange/core/api/order/OrderSubmissionService.kt).

### 기존 기반을 재사용하는 방법

| 이미 있는 부분 | ARCH-02에서의 사용 | ARCH-02에서 추가한 부분 |
| --- | --- | --- |
| `ModuleRegistration` | 발견한 JVM 프로젝트와 운영·비운영 등록을 먼저 대조 | 허용표의 출발 모듈·목적지가 등록과 일치하는지도 확인 |
| `ProductionScopeImporter.load` | 같은 main 출력을 읽고 누락·중복·혼입·미해석 내부 타입을 거절 | `classesByModule`에서 클래스 전체 이름 → 실제 소속 모듈 표를 만든다 |
| `ProductionScope` / `RoleClassifier` | 기존 ARCH-01 입력과 역할 검사는 유지 | ARCH-02는 역할 필터를 거치지 않고 모든 수집 클래스를 사용 |
| `architecture-tests/build.gradle.kts` | 운영 main 컴파일·입력 추적·테스트 실행 경로 유지 | main의 직접 프로젝트 의존 정보와 명시적인 빈 목록 전달 |
| `ProductionArchitectureTest` | 실제 운영 코드에 예제와 동일한 검사 규칙 적용 | 기존 P01을 유지하고 독립된 ARCH-02 운영 검사 P02를 추가. 두 검사는 각각 준비 조건을 확인하며 실행 순서에 의존하지 않는다 |

규칙 파일은 기존 `rules/ModuleDependencyDirection.kt`, 입력 해석은 `support/ProjectDependencies.kt`에 둔다. 새 검사 프레임워크나 별도 수집기는 만들지 않는다. ARCH-01 진단 형식을 깨지 않고 ARCH-02에 필요한 모듈·근거 종류를 표현한다.

소속 판단은 패키지 접두어가 아니라 **실제 모듈별 출력에서 수집한 클래스 목록**을 사용한다. 다른 모듈에 같은 패키지가 있어도 구분한다. 같은 클래스 이름이 두 모듈에 있거나 소속을 못 정하면 입력 준비 오류다. Gradle의 `:domain-order`와 기존 수집기의 `domain-order`는 명시적으로 대응시킨다. 중첩 프로젝트의 마지막 이름만 잘라 소속을 추측하지 않는다.

### 입력 → 판단 → 통과·실패 보고

1. **Gradle이 입력을 준비한다.** 기존 운영 main 출력과 발견·등록 목록에 더해, 각 운영 모듈의 main 컴파일·런타임 구성에서 직접 프로젝트 의존 정보를 읽는다. 외부 라이브러리 전체를 해석한 결과로 직접 의존을 추정하지 않는다.
2. **판단할 자료가 충분한지 확인한다.** 모듈 등록·수집 오류, 허용표 누락, Gradle 입력 누락·손상·알 수 없는 프로젝트가 있으면 `검사 준비 실패 / ARCH-02 미평가`로 끝낸다. 일부 정상 입력만 골라 통과시키지 않는다.
3. **코드의 직접 참조를 비교한다.** `JavaClass.directDependenciesFromSelf`가 제공하는 참조의 출발·대상 클래스를 소속 모듈로 바꾼다. 배열은 원소 타입으로 판단한다. 같은 모듈은 통과, 다른 운영 모듈은 허용표와 비교한다. 대상의 참조를 다시 따라가 전이 경로를 직접 참조로 만들지 않는다.
4. **Gradle의 직접 선언을 비교한다.** 같은 허용표로 출발·목적지 프로젝트를 비교한다. 사용하지 않는 선언도 대상이다. 목적지 프로젝트가 다시 선언한 의존은 출발 모듈의 직접 선언으로 취급하지 않는다.
5. **결과를 함께 보고한다.** 준비 오류가 없으면 두 종류의 위반을 모아 정렬한다. 어느 한쪽이 정상이더라도 다른 쪽 위반을 숨기지 않는다. 위반 0건이면 `ARCH-02 통과`, 1건 이상이면 `ARCH-02 위반`과 근거를 보고하고 테스트를 실패시킨다.

```mermaid
flowchart TD
  A[운영 클래스와 Gradle 직접 의존 준비] --> B{누락 없이 판단할 수 있는가}
  B -->|아니오| C[준비 실패 · ARCH-02 미평가]
  B -->|예| D[코드 참조와 직접 선언을 허용표에 비교]
  D --> E{금지된 직접 방향이 있는가}
  E -->|없음| F[ARCH-02 통과 · 검사 범위 보고]
  E -->|있음| G[ARCH-02 실패 · 두 근거의 위반 보고]
```

코드 예제에서 **의도한 위반을 발견하면 그 테스트는 성공**한다. 실제 운영 코드의 금지 방향을 발견하면 운영 준수 테스트는 실패한다. 컴파일 실패·입력 누락은 규칙의 탐지 성공이나 의도한 TDD Red로 세지 않는다.

### Gradle 입력을 빠뜨리지 않는 계약

`main`의 컴파일·런타임 구성 이름은 `SourceSet`에서 얻는다. 각 구성의 `hierarchy`를 순회하고 해당 구성의 직접 `dependencies` 중 `ProjectDependency`를 읽는다. `allDependencies`와 같은 구성 상속 범위를 다루면서 선언한 구성 이름을 보존한다. 다른 프로젝트가 선언한 전이 의존은 펼치지 않는다. 진단에는 출발/대상 프로젝트 경로, 검사 구성, 선언한 구성, 빌드 파일을 보존한다. 같은 선언이 컴파일·런타임 양쪽에서 보이면 묶되 어느 경로에서 발견했는지 잃지 않는다.

- 모든 운영 모듈에 컴파일·런타임 기록이 있어야 한다. **의존 0개인 정상 기록**과 **기록 자체가 빠진 상태**를 구분한다. 누락·파싱 실패 시 빈 목록으로 대체하지 않는다.
- 실제 발견 목록·등록 목록·출력 소속·정책 행을 대조한다. 새 운영 모듈에 허용표가 없으면 기본 허용/기본 제외로 처리하지 않고 준비 실패로 보고한다.
- 직렬화 방법은 구현 세부지만, 중복·모순된 기록과 모르는 프로젝트 경로를 검출해야 한다. 외부 라이브러리와 등록된 비운영 프로젝트는 구분해서 기록한다.
- 전달 정보는 기존 테스트 작업의 `inputs.property`에도 등록한다. 의존 선언만 달라져도 재평가되도록 하며, 예전 파일·결과로 대신하지 않는다. 순서는 정규화한다.
- `build.gradle.kts` 텍스트의 `project(...)` 검색은 조사 참고로만 쓴다. 별칭·공통 빌드 설정·상속 구성을 놓칠 수 있으므로 실제 검사 입력으로 사용하지 않는다.

공식 근거: [Gradle Configuration](https://docs.gradle.org/current/javadoc/org/gradle/api/artifacts/Configuration.html), [ProjectDependency](https://docs.gradle.org/current/javadoc/org/gradle/api/artifacts/ProjectDependency.html), [SourceSet](https://docs.gradle.org/current/javadoc/org/gradle/api/tasks/SourceSet.html), [ArchUnit 의존 분석](https://www.archunit.org/userguide/html/000_Index.html). 프로젝트의 Gradle 9.5.1 설치 API에서 `getAllDependencies`, `getHierarchy`, `ProjectDependency.getPath`의 존재를 확인했다. **실제 Kotlin DSL 연결·직렬화·구성 상속·입력 변경 재평가를 Gradle TestKit으로 확인했다.** 선언 구성을 보고하기 위해 `allDependencies`와 같은 구성 상속 범위를 `hierarchy`의 직접 `dependencies`로 읽는다. 전이 프로젝트 그래프를 펼치지 않는다. 버전 업그레이드는 이번 범위가 아니다.

### 사람이 읽을 보고 내용

| 결과 | 반드시 보일 내용 |
| --- | --- |
| 준비 실패 | 실패 단계, 오류 원인, 빠진 모듈/구성/타입, ARCH-02 미평가. 기존 등록·수집 오류 코드를 재사용하고 새로운 입력 오류는 구별한다. |
| 코드 참조 위반 | ARCH-02, 코드 참조라는 근거, 출발 모듈·타입, 대상 모듈·타입, 참조 설명, 가능한 소스 파일·실제 행, 허용 대상 목록, 이 명세 경로. |
| Gradle 선언 위반 | ARCH-02, 직접 프로젝트 의존이라는 근거, 출발/대상 프로젝트, 컴파일·런타임 구분과 선언 구성, 빌드 파일, 허용 대상 목록, 이 명세 경로. |
| 통과 | 검사한 모듈·클래스·직접 참조·Gradle 선언 수, 제외한 비운영 목적지, 평가한 규칙과 미평가 규칙. 위반 0건이 빈 입력을 뜻하지 않아야 한다. |

예시 문구는 “`domain-matching`의 `FeeUsingMatcher`가 `domain-fee`의 `FeeCalculator`를 직접 참조했습니다. 매칭에서 허용하는 대상은 common, order입니다.”처럼 쓴다. 이는 설명용 가상 클래스이며 현재 코드에서 발견한 위반이 아니다. 소스 행이 없는 메타데이터 참조나 Gradle 선언에는 행 번호를 지어내지 않는다. 같은 근거의 중복만 제거하고, 서로 다른 코드 참조와 Gradle 선언은 각각 남긴다.

### 정상·위반·누락 수용 사례

아래 번호는 **설계 식별자**이며 테스트 메서드의 이름이나 개수가 아니다. 실제 연결과 결과는 아래 로컬 검증 기록을 따른다. 예상 결과는 위 허용표와 입력 완전성 계약에서 먼저 정한다. 검사 구현의 허용 목록을 그대로 복사해 기대값을 만들지 않는다.

| 사례 | 준비한 입력 | 기대 결과와 근거 |
| --- | --- | --- |
| D01 같은 모듈·허용 방향 | 같은 모듈 참조, matching → order, order → fee 및 표의 나머지 허용 방향 | 위반 없음. 허용표의 모든 행을 사례로 확인한다. |
| D02 반대 방향 | common → order, ledger → order, 도메인 → app-api 등 허용표 밖 방향 | 해당 금지 방향만 위반. 운영 모듈 간 서로 다른 출발·대상 조합을 표와 대조한다. |
| D03 간접 연결과 직접 참조 | Gradle은 matching → order → fee. 코드에도 matching → order, order → fee만 존재 | 위반 없음. fee가 전이 의존에 있다는 이유만으로 matching의 직접 의존으로 만들지 않는다. |
| D04 전이 노출을 통한 우회 | D03에 matching 클래스의 fee 타입 직접 참조를 추가 | 코드 근거 matching → fee 위반. Gradle 선언 두 방향은 정상이다. |
| D05 허용된 전이 노출 사용 | app-api의 Gradle은 order만 직접 선언, 코드는 fee도 직접 사용 | 위반 없음. 허용 방향과 직접 선언의 일치 여부는 다른 계약이다. |
| D06 역할·생성 코드의 우회 | matching의 포트·실행기·실제 생성/중첩 클래스가 fee를 직접 참조 | 각각 위반. ARCH-01 역할 제외를 재사용하지 않는다. |
| D07 참조 모양과 위치 | 금지 대상이 필드, 인자/반환값, 제네릭, 상속/어노테이션, 배열 원소, 호출에 남은 예제 | 바이트코드에서 관측되는 직접 참조는 위반. 각 예제에 의도한 참조가 실제로 존재하는지 먼저 확인한다. 행 부재는 허용하되 임의 행은 금지한다. |
| D08 소속과 외부 타입 | 서로 다른 모듈에 같은 패키지의 서로 다른 타입, 일반 외부 타입 참조 | 실제 출력 소속으로 금지 방향을 잡는다. 외부 타입은 ARCH-02의 운영 모듈 방향 대상에 넣지 않는다. |
| G01 사용하지 않는 선언 | matching의 main에 fee 프로젝트 의존만 추가, 코드 참조는 없음 | Gradle 근거 위반. 코드 사용 여부와 무관하다. |
| G02 구성에 숨은 선언 | 같은 금지 선언을 compileOnly, runtimeOnly, main 구성의 사용자 정의 상위 구성에 각각 배치 | 각각 Gradle 근거 위반. main의 유효 직접 선언 경계를 확인한다. |
| G03 테스트·전이 구분 | testImplementation의 의존, matching → order → fee 간접 연결 | 테스트 전용 선언 제외, 전이 fee를 matching 직접 선언으로 세지 않음. main으로 상속됐다면 더 이상 테스트 전용이 아니다. |
| G04 빈 값과 누락 | common의 컴파일·런타임 의존 목록이 각각 빈 기록인 경우 / 한 기록을 아예 제거한 경우 | 전자는 정상, 후자는 준비 실패. 0개와 미전달은 다르다. |
| G05 실제 Gradle 연결 | 최소 임시 다중 모듈 프로젝트에서 G01–G04 구성. 실제 빌드 입력 수집 코드를 사용 | 실제 선언이 검사 입력까지 도달하고 변경 시 재평가되는지 확인. 수동 리스트만 넣는 단위 테스트로 대신하지 않는다. |
| G06 지연 기본 의존 | matching의 runtimeOnly에 `defaultDependencies`로 fee를 등록. 의존 해석 전·후를 같은 실제 수집 스크립트로 읽음 / 명시한 common 의존이 있는 경우도 비교 | 빈 runtimeOnly에만 해석 후 fee가 추가되고 ARCH-02 위반 1건. 입력이 달라지면 snapshot 재실행. common을 이미 선언했다면 기본 fee는 추가되지 않고 위반 0건, 입력도 동일. |
| S01 기존 수집 오류 | 빈 전체/모듈, 내부 참조 대상 누락, 중복 클래스/소속 | 기존 준비 오류, ARCH-02 미평가. 이미 있는 수집 회귀 테스트를 재사용하고 연결 경계만 보완한다. |
| S02 정책·등록 누락 | 발견된 새 프로젝트 미등록 / 등록된 새 운영 모듈의 정책 행 누락 / 정책에 알 수 없는 대상 | 준비 실패. 모르는 대상을 자동 허용하거나 제외하지 않는다. |
| S03 입력 손상 | Gradle 정보 없음, 파싱 실패, 상충하는 중복 기록, 알 수 없는 목적지 | 준비 실패. 위반 0건으로 둔갑하지 않는다. |
| R01 두 종류의 근거 | 코드와 Gradle에 각각 허용·금지 방향을 섞고 입력 순서를 변경 | 금지된 근거만 빠짐없이 보고, 정렬 결과 안정적, 필요한 위치·명세 연결 유지. |
| P02 실제 운영 적용 | 최신 통합 기준의 전체 운영 출력과 실제 Gradle 입력 | 위 계약을 같은 검사 함수로 평가한다. 실제 여섯 운영 모듈에서 준비 오류·위반 0건을 확인했다. 아래 실행 범위에 한정한다. |

G05는 Gradle TestKit과 실제 수집 스크립트로 구현·검증했다. 현재 저장소를 일부러 오염시키거나 검사 규칙과 별개의 모조 수집기를 만들지 않는다. Kotlin 생성 코드 사례는 이 저장소의 컴파일러로 만든 실제 `.class`를 사용한다. 모든 언어 기능을 지원한다고 확대하지 않는다.

G06은 [PR #27 독립 리뷰의 선택적 보완](https://github.com/0Chord/coin-exchange/pull/27#pullrequestreview-5324683769)에 따른 회귀 사례다. Gradle의 `defaultDependencies`는 해당 구성에 명시한 의존이 없고 의존 해석에 참여할 때 실행된다. 단순 선언 목록 순회가 이 동작을 강제하지는 않는다. 해석 전 입력을 전체 준수의 증거로 쓰지 않으며, 해석 후 동일 수집 스크립트에 선언이 나타나고 규칙까지 전달되는지 확인한다. 현재 운영 검사에서의 탐지와 모든 플러그인·실행 순서에 대한 보장은 구분한다. 이 보완은 허용표나 수집기의 의존 해석 정책을 바꾸지 않는다.

### 이번 PR의 완료 기준과 제외 범위

다음은 **이번 PR의 수용 조건**이다. 로컬 충족 근거는 아래 검증 기록에 있고, 원격 CI·리뷰는 PR에서 확인한다.

- 기존 등록·수집·ARCH-01 계약을 유지하고, 여섯 운영 모듈의 코드 직접 참조 및 Gradle 직접 선언에 ARCH-02를 실제 적용한다.
- 정상/위반 예제, 누락으로 거짓 통과하지 않는 사례, 실제 Gradle 전달 경계를 검증한다. 기대값과 실패 원인이 명세에 연결되어야 한다.
- 기존 57개 사례와 추가 사례가 통과하고, 실제 운영 검사에 준비 오류·금지 방향이 없다. 숫자만 유지하는 것을 완료 기준으로 삼지 않는다.
- 독립 명령은 기존 `./gradlew :architecture-tests:test --no-daemon --console=plain`을 사용한다. 운영 main 컴파일은 필요하지만 서버·DB·Docker·다른 모듈 테스트를 선행 실행하지 않는다. 작업 연결 변경은 `--dry-run`과 실제 실행 근거로 확인한다.
- HTML/XML은 기존 `architecture-tests/build/reports/tests/test/index.html`, `architecture-tests/build/test-results/test/`에 남긴다. 실행 커밋·범위·결과를 기록하고 새 PR의 기존 필수 CI도 통과한다. 전체 CI의 Docker 요구와 독립 구조 검사 명령은 구분한다.
- 사람에게 허용/금지/준비 실패 한 사례씩 입력부터 보고까지 설명하고, 이번 변경과 근거를 리뷰 HTML에서 연결한다.

**제외:** ARCH-06/08 구현, ARCH-03/04/05의 새 배치 강제, 이름·폴더 이동, 거래 동작·저장·동시성·주문장 소유권 변경, Trivy/PIT 도입, 새 CI 운영 정책, #19 전체 종료. 현재 코드에서 예상하지 못한 실제 금지 방향이 나오면 해당 경로와 수정/정책 재검토 이유를 먼저 제시한다. 광범위한 예외나 기준 변경으로 숨기지 않는다.

**기술적 한계:** 리플렉션·문자열 로딩·바이트코드에서 사라진 참조와 런타임 호출 순서는 보장하지 않는다. 이번 Gradle 입력은 현재의 단일 빌드 프로젝트 의존이다. composite/included build, dependency substitution, 파일 의존으로 다른 프로젝트 출력을 직접 꽂는 구성을 지원한다고 주장하지 않는다. 해당 구성 도입 시 별도 경계 설계와 수용 사례를 추가한다.

### 구현을 나눈 네 단위

| 작은 결과 | 구현한 범위 | 리뷰에서 판단할 것 |
| --- | --- | --- |
| 1. 코드의 한 방향을 구별 | D01/D04/D08 중심: 출력 소속을 사용해 matching → order는 허용하고 matching → fee는 거절 | 같은 패키지·전이 노출에도 직접 방향을 제대로 구분하는가 |
| 2. 코드 검사 경계 완성 | 나머지 모듈 조합, 역할·참조 형태, 기존 준비 오류 연결 | 순수 도메인 이외 클래스나 누락 때문에 거짓 통과하지 않는가 |
| 3. 선언만 있는 의존 검사 | G01–G06, S02–S03의 실제 Gradle 입력 연결 | 사용하지 않는 금지 선언과 누락을 실제로 잡는가 |
| 4. 운영 활성화·보고 | R01/P02, 기존 회귀, 독립 명령·CI·리뷰 근거 | 두 입력이 모두 검증됐을 때만 이번 PR 완료로 볼 수 있는가 |

합의한 허용표·책임 경계를 유지했다. 두 입력을 같은 허용표로 판단한다. 역할 전체 포함, Gradle 입력 연결과 진단 형태를 구현하고 아래 범위에서 검증했다.

Gradle 9.5.1의 실제 입력 추출·변경 추적(G05), 작성한 Kotlin 예제의 바이트코드 참조(D06/D07), 현재 운영 전체의 준수(P02)를 확인했다. 지원한다고 명시하지 않은 빌드 구성·런타임 참조는 기존 한계로 남는다. 게시·원격 CI·독립 리뷰의 상태는 PR에서 확인한다. 로컬 검증 결과를 원격 통과나 독립 리뷰 완료로 대신하지 않는다.

## ARCH-02 로컬 검증 기록

기준 `0f709c3` 위의 `test/module-deps/19` 작업 파일을 검증했다. 이 절은 위 설계 계약의 실제 구현 결과다. [쉬운 흐름 리뷰](architecture-02-review.md), `engineering/architecture-02-verification.json`의 실행 집계와 소스 SHA256을 함께 확인한다.

| 명세 | 구현·검사 위치 | 결과 |
| --- | --- | --- |
| D01–D08 | `ModuleDependencyDirection.inspectBytecode`, `ModuleDependencyContractTest` | 실제 출력 소속, 36개 방향 조합, 직접/전이 구분, 모든 역할과 작성한 참조 형태 확인 |
| G01–G04, S02–S03 | `inspectGradle`, `ProjectDependencies.read`, `ProjectDependencyContractTest` | 금지된 미사용 선언, 빈 기록/누락, 중복·미등록·모순 입력 구분 |
| G05–G06 | `gradle/project-dependencies.gradle.kts`, `GradleDependencyWiringTest` | 실제 main의 compileOnly/runtimeOnly·상속 구성, 테스트·전이 제외, 입력 변경 재평가, 중첩 프로젝트 경로·지연 기본 의존의 해석 전후와 미추가 경계 확인 |
| S01, R01 | 기존 수집 테스트 + `ModuleDependencyContractTest` | 준비 오류 시 전체 미평가, 양쪽 위반 합산·정렬, 실제 소스 17·20행과 위치 부재 구분 |
| P02 | `ProductionArchitectureTest` | 운영 6개 모듈·113개 클래스, 내부 타입 직접 참조 1,473개, main 구성 12개, 직접 프로젝트 선언 10개. 준비 오류·ARCH-02 위반 0 |

- 첫 코드 검사 Red: 3개 중 금지 사례 2개 실패. 빈 검사기가 위반을 놓쳤다는 기대 결과 불일치였다.
- Gradle 판정 Red: 8개 중 위반·누락·입력 해석 6개 실패. 컴파일/환경 오류와 구분했다. 테스트 검토 후 금지 선언 개수 어설션도 명시했다.
- 테스트 기대값은 합의된 허용표·손상 입력 계약·실제 예제에서 정했다. 같은 AI의 자체 검토이며 독립 PR 리뷰나 사람의 이해 완료가 아니다.
- 리뷰 보완 집중 실행 `./gradlew :architecture-tests:test --tests '*GradleDependencyWiringTest' --no-daemon --console=plain`: **4개 통과**, 실패·오류·skip 0. 아래 전체 빌드에서도 구조 검사 81개가 실행·통과했다.
- `./gradlew :architecture-tests:test --dry-run --no-daemon --console=plain`: 기반 커밋 `6854274`에서 확인했고 이번 보완은 작업 연결을 바꾸지 않아 그 근거를 재사용했다. 다른 운영 모듈의 `test` 작업을 선행하지 않음을 확인했다. dry-run의 SKIPPED는 실제 테스트 생략 기록이 아니다.
- `./gradlew build --no-daemon --continue --stacktrace --rerun-tasks`: **전체 324개 통과**, 실패·오류·skip 0. 기존 PostgreSQL 통합 테스트 포함. 새 원격 CI 결과가 아니라 로컬에서 CI와 같은 빌드 명령을 실행한 근거다.
- 제품 실행 코드, HTTP 계약, SQL, 주문장·실행기 동작은 바꾸지 않았다. ARCH-06/08과 #19 전체 완료는 이번 범위 밖이다. 게시·원격 CI·리뷰·병합 여부는 PR의 상태를 따른다.

추가한 G06 두 테스트는 검사 동작을 바꾸지 않는 회귀 보완이다. 첫 집중 실행에서 macOS 임시 경로 별칭 비교 1건을 보정했고 이후 4개가 통과했다. 이 실패는 검사기의 행동 수준 TDD Red가 아니다. 검토 커밋 `6854274`의 독립 리뷰와 새 두 테스트에 대한 자체 검토를 구분한다.

## 병합된 기반 — PR #26 기록

아래는 PR #26 병합 당시의 대상 준비·ARCH-01 계약이다. 그때 후속 범위였던 ARCH-02의 현재 구현·검증 상태는 위 절을 따른다.

## 목적과 경계

검사 대상이 빠진 상태에서 위반이 없다고 통과하거나, 순수 도메인이 외부 기술에 의존하는 변경을 놓치지 않게 한다.
전용 `architecture-tests` 모듈은 운영 코드를 컴파일한 `.class` 파일을 읽는다. 서버·DB·Docker를 시작하지 않으며 다른 모듈의 테스트를 선행 실행하지 않는다.

| PR #26에서 제공 | 후속 작업으로 남음 |
| --- | --- |
| 모듈 등록, 운영 클래스 수집, 역할 구분 | ARCH-02 모듈 의존 방향, ARCH-06 포트 기술 누출, ARCH-08 운영의 테스트·벤치마크 역의존 |
| ARCH-01 정상·위반 예제와 실제 운영 코드 검사 | ARCH-03/04/05 예제 검증. 운영 적용은 #20–21 |
| 독립 실행 명령, 오류의 규칙·대상·위치 표시 | #22–23의 상태·저장·실행 흐름 계약, #25의 후속 CI 운영 검증 |

거래 동작, HTTP API, `UPDATE … RETURNING`, 도메인의 검증 후 새 불변 객체 반환, 가변 주문장과 실행기의 구분은 변경하지 않는다.
구조 검사 통과는 금액 계산, 호출 순서, 동시성, DB 원자성, 시간 초과 후 롤백을 증명하지 않는다.

## 주석 기준

- 설명 주석은 한국어로 쓴다. 타입·함수 이름과 외부 API 식별자는 원래 표기를 유지한다.
- 호출자가 알아야 할 입력 조건, 반환값의 의미, 실패·부작용은 필요한 함수에 KDoc으로 남긴다. 모든 선언에 문서 주석을 붙이거나 매개변수 이름을 그대로 풀어 쓰지 않는다.
- 인라인 주석은 독립적인 수집 목록이 필요한 이유, 테스트 폴더의 상위 경로도 거절하는 이유처럼 코드만으로 놓치기 쉬운 판단을 설명한다.
- 여러 클래스에 걸친 전체 흐름과 긴 학습 설명은 리뷰 문서에 둔다. 주석의 양이나 영어 사용 여부만으로 품질을 판정하지 않고, 실제 동작과 맞는 정보를 주는지 확인한다.

## 실행 흐름

1. Gradle이 운영 여섯 모듈의 main 코드를 컴파일하고 출력 폴더를 전달한다. 실제 JVM 프로젝트 목록은 등록 목록과 독립적으로 찾는다.
2. 실제 모듈과 운영·비운영 등록을 비교한다. 미등록, 실제로 없는 모듈, 양쪽에 중복 등록한 모듈을 오류로 보고한다.
3. 수집기가 실제 파일의 클래스 이름과 ArchUnit 읽기 결과를 대조한다. 누락·중복·오염·빈 대상·읽기 실패를 오류로 보고한다.
4. 수집한 도메인 타입에서 명시한 포트·실행기를 구분한다. 새 도메인 타입은 기본 포함하고 미분류 인터페이스는 검토를 요구한다.
5. `ProductionArchitectureTest`는 등록·수집·역할 오류가 없을 때만 같은 ARCH-01 규칙을 실제 운영 코드에 적용한다.
6. 위반이 없으면 이번 활성 규칙 범위에서 통과한다. 오류나 위반이 있으면 테스트가 실패한다.

규칙 자체 테스트와 운영 준수 테스트는 별개다. 위반 예제에서 기대한 위반을 찾으면 **그 예제 테스트는 통과**한다. JUnit 테스트 메서드의 실행 순서에 의존하지 않는다.

## 수집·역할 계약

- 운영 모듈: `domain-common`, `domain-fee`, `domain-order`, `domain-ledger`, `domain-matching`, `app-api`.
- 비운영 등록: `architecture-tests`, `benchmark-jmh`. 이름만 보고 자동 제외하지 않는다.
- 모듈별 대표 타입은 입력 검증에 사용한다. 대표 타입만 읽는 방식으로 전체 클래스 수집을 대신하지 않는다.
- 테스트·fixture·JMH 출력, 그 상위 폴더, 등록한 금지 클래스가 운영 원본 집합에 섞이면 실패한다.
- 경로 별칭은 정규화한다. 별도 파일의 같은 클래스 이름과 같은 파일의 복수 모듈 소속은 각각 오류다.
- 실제 파일의 이름은 Java 25 ClassFile API로 읽고, ArchUnit 결과와 비교한다. 파일 하나를 읽지 못해도 정상으로 간주하지 않는다.
- 프로젝트 내부 직접 참조 대상이 운영 출력 목록에 없으면 실패한다. 내부 이름 범위는 `com.exchange.core.` 및 `com.exchange.architecture.`이며 새 네임스페이스 도입 시 갱신한다.
- 도메인 모듈은 기본 검사 대상이다. `app-api` 전체를 순수 도메인으로 분류하지 않는다.
- 포트: `OrderReservationStore`, `BalanceStore`, `LedgerTransactionStore`, `MatchingEventStore`, `MatchingEventPublisher`. 실제 전체 이름은 `ProductionScope`에 등록한다.
- 실행기: `MarketCommandProcessor`, `InMemoryMarketCommandProcessor`, `MarketWorker`, `MarketCommandProcessorKt`와 바이트코드의 포함 관계로 확인한 중첩 타입.
- 검토된 순수 인터페이스: `MatchingCommand`, `MatchingEvent`. 새 인터페이스를 포트로 가정하여 조용히 제외하지 않는다.
- 같은 파일에 있는 값 객체·예외를 포트와 함께 제외하지 않는다. 각 도메인 모듈의 순수 집합이 비면 실패한다.

## ARCH-01 계약

순수 도메인 역할의 타입과 그 중첩 타입을 검사한다.

| 허용 | 위반으로 보고 |
| --- | --- |
| 값 객체·계산기 간 협력, data/value class 생성 멤버 | Spring, JPA, JDBC 의존이 어노테이션·필드·인자·반환값·제네릭 등에 남음 |
| 포트 선언과 포트 타입 보유 | 등록된 외부 포트 또는 구현체의 메서드 호출·메서드 참조 |
| 별도 실행기의 동시성 제어 | 순수 타입의 HTTP·명시된 네트워크 I/O 타입 참조 |
| 역할 밖 애플리케이션·인프라의 기술 사용, URI 값 타입 | 명시된 Kafka·PostgreSQL·Hibernate 클라이언트 의존 |

기술 목록은 `DomainTechnologyIndependence`에 명시한다. JDK/Kotlin 전체를 금지하지 않는다.
Kotlin 생성 타입은 이름 패턴으로 일괄 제외하지 않는다. 중첩·람다·파일 파사드에 남은 기술 호출도 사례로 확인한다.
바이트코드로 사라진 표현, 리플렉션, 모든 간접 콜백과 모든 I/O를 추적한다고 주장하지 않는다.

위반에는 규칙 ID, 원본 모듈·타입, 참조 설명, 대상 타입, 가능한 소스 파일·행, 본 명세 경로를 제공한다.
행 정보가 없으면 정보 없음으로 남기며 추측하지 않는다. 진단은 중복을 제거하고 정렬한다.

## 실행과 근거

```sh
./gradlew :architecture-tests:test --no-daemon --console=plain
```

보고서: `architecture-tests/build/reports/tests/test/index.html`, `architecture-tests/build/test-results/test/*.xml`.
표준 `check`/`build`에도 검사 모듈이 포함된다. 기존 전체 CI의 `build`에는 다른 모듈의 Testcontainers 테스트가 있으므로 Docker가 필요하다.

| 검사 집합 | 사례 수 |
| --- | ---: |
| 모듈 등록 M01–M05 | 5 |
| 대상 수집 S01–S22 | 22 |
| 역할 분류 C01–C04 | 4 |
| ARCH-01 A01–A23 | 23 |
| Gradle 준비 W01–W02 | 2 |
| 실제 운영 적용 P01 | 1 |

실행한 정확한 커밋과 결과는 PR의 검증 기록 및 CI를 따른다. 이 문서의 사례 수 자체가 실행 성공의 증거는 아니다.

### 포트 접근의 회귀 사례

순수 도메인은 외부 포트를 선언하거나 타입으로 보유할 수 있지만, 호출하거나 메서드 참조로 꺼내서는 안 된다.
다음 세 사례는 기존 검사 동작을 유지하기 위한 테스트이며 새 금지 규칙을 추가하지 않는다.

| 사례 | 검사기에 넣는 예제 | 기대 결과와 이유 |
| --- | --- | --- |
| A21 구현체 직접 호출 | 순수 도메인이 `BalancePortImplementation.save(...)` 호출 | 포트 인터페이스만 등록해도 구현 관계를 따라 ARCH-01 위반을 보고한다. 구현체 이름으로 호출하는 우회를 막는다. |
| A22 포트 메서드 참조 | 순수 도메인이 `DomainBalancePort`의 `port::save` 반환 | 참조를 실제 실행하지 않아도 외부 작업을 꺼낸 접근으로 보고한다. 단순 타입 보유와 다르다. |
| A23 구현체 메서드 참조 | 순수 도메인이 `BalancePortImplementation`의 `port::save` 반환 | 구현체를 통한 메서드 참조도 동일한 경계 위반이다. |

세 테스트는 예제와 Kotlin이 만든 참조용 클래스의 바이트코드를 읽는다. 예제의 `persist`·`saveAction`·`save`를 실행하거나 DB에 저장하지 않는다.
입력에 해당 접근이 있는지 먼저 확인하고, 진단의 규칙·출발 타입·대상 타입·`save` 접근·소스 파일·실제 행·명세 경로를 확인한다.
기존 A03·A17은 선언·타입 보유를 허용하는 반대 사례다. 의도한 위반을 검출해야 테스트가 통과하며, 기존 구현이 계약을 충족하면 첫 실행부터 통과할 수 있다.

## 작은 단위로 읽기

먼저 **파일 두 개 중 하나를 읽지 못했다면 통과할 수 있는가** 하나를 본다.

- 입력: `ScopeValue`, `AnotherScopeValue` 파일이 있지만 일부러 첫 클래스만 반환하는 reader를 사용한다.
- 기대: 두 번째 클래스의 `INCOMPLETE_IMPORT` 오류가 있어야 한다.
- 테스트: `ImportScopeContractTest`의 S09.
- 구현: `ProductionScopeImporter.load`의 `expected - observed` 비교.
- 연결: `ProductionArchitectureTest`가 수집 오류를 확인하여 ARCH-01 이전에 실패한다.

이 사례가 파일 목록 자체의 정확성, 역할 구분, 모든 구조 규칙까지 증명하는 것은 아니다. 다른 판단은 각각 해당 테스트·구현과 대조한다.
