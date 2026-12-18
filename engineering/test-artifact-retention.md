# Docker와 Aeron 테스트가 남기는 파일

테스트를 다시 실행할 때는 새 run ID로 빈 볼륨을 만든다. 복구 시나리오 안의 노드 정지, 재시작, 리더 교체에는 원본 볼륨을 그대로 쓴다. 마지막 검증과 진단 수집이 끝나면 해당 실행이 만들었던 자원만 정리한다.

## 종료 순서

1. 진행 중인 클라이언트를 닫고 노드의 종료 상태와 마지막 관찰을 수집한다. 실패했어도 다른 노드의 진단 수집과 정리를 시도한다.
2. 자금 복제 시험은 노드의 Archive와 cluster 파일을 임시 위치에 복사한다. 파일의 상대 경로, 읽은 바이트 수, SHA-256을 기록하고 복사 도중 예외가 나도 임시 위치를 지운다.
3. 실행 전용 Compose 프로젝트에 `down --volumes --remove-orphans`를 적용한다. 자금 복제와 HTTP 접수 시험은 `com.docker.compose.project` 레이블로 볼륨이 남았는지 다시 조회한다. 종료나 조회 실패는 테스트 실패로 남긴다.
4. 직접 빌드한 테스트 이미지 태그만 삭제한다. 주문 복제의 첫 사례는 뒷 사례가 같은 이미지를 쓰는 동안 태그를 유지한다. 공유받은 사례는 원 소유자의 태그를 삭제할 수 없다.
5. [VerificationCommands](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/VerificationCommands.kt)를 쓰는 시험에 성공하면 명령별 표준 출력과 표준 오류를 `commands.zip`에 원래 파일명으로 보관한다. 전 항목을 다시 읽어 크기와 CRC를 점검한 뒤 낱개 파일을 지운다. 압축이 실패하면 원본을 남긴다. 독립된 HTTP 부하 시험에서는 `cli-*.log`로 관찰 기록을 남긴다.

[JVM 테스트](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/DevelopmentMarketMainTest.kt)는 각 테스트의 `@TempDir` 아래에 전용 디렉터리를 만들고 자식 JVM을 먼저 종료한다. [주문 클라이언트](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/DevelopmentOrderClientTest.kt)와 [메시지 출처 시험](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/ClusterMessageOriginNodeTest.kt)도 같은 수명으로 관리한다.

## 보관한 Archive 재생

[세 복제본 재생 시험](../app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/SavedArchiveReplayReader.kt)은 원본과 겹치지 않는 새 작업 폴더에서 각 노드를 재생한다. 세 노드의 메시지 비교와 원본 지문 대조를 통과하고 `replay-report.json`을 저장한 경우에만 작업 폴더 안의 `archive`, `cluster`, `replay-driver`, `replay-mark`를 지운다. 비교에 쓴 `messages.sarp`와 `descriptors.json`은 노드마다 남는다. 검증에 실패하면 원인 조사에 쓸 사본도 남는다.

## 실패 원인 확인

| 파일 | 확인할 내용 |
| --- | --- |
| `app-api/build/reports/aeron-funding/<runId>/result.json` | 시나리오, 입력, 로그 위치, 관찰 결과, 정리 실패와 명령별 파일명 |
| `node0-records.tsv`, `node1-records.tsv`, `node2-records.tsv` | 자금 복제 시험에서 수집한 파일별 크기와 지문. 이 표로 거래 로그를 재생할 수는 없다. |
| `app-api/build/reports/aeron-http/<runId>/result.json`, `http.json` | HTTP 요청과 관찰, 정리 결과 |
| `commands.zip` 또는 `command-N.stdout.log`, `command-N.stderr.log` | `result.json`의 `commands`에 적힌 명령의 출력 |
| `app-api/build/test-results/test/TEST-*.xml` | JUnit 판정과 실패 위치 |

테스트 JVM이 강제 종료되면 종료 코드가 동작하지 않을 수 있다. 그때는 실행 보고서의 ID, Compose 레이블, 중지된 컨테이너까지 포함한 참조 여부를 대조한다. 사용자 데이터, 실행 중인 실험, 별도로 보존한 복구용 이미지와 백업은 테스트의 삭제 대상에 들어가지 않는다. 테스트 코드에서는 Docker 전체 캐시나 다른 프로젝트의 볼륨을 정리하지 않는다.

```bash
cd /Users/0chord/Desktop/exchange-core
./gradlew :app-api:test --tests '*SavedArchiveReplayTest' --tests '*DockerVerificationCleanupTest' --tests '*VerificationCommandsTest' \
  --tests '*DockerFundingReplicationTest' --tests '*DockerHttpOrderAdmissionTest' --tests '*DockerOrderReplicationTest'
```
