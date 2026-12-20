# 거래 입력과 응답의 이전 인코딩

기준 커밋 `e9e0bbd3b254552b89e5902b0782868dc304a713`의 실행 코드로 만든 테스트 데이터다.
디코더와 인코더가 동시에 바뀌어도 과거 로그를 읽을 수 있는지 검사한다.
테스트 실행 중에 파일을 새로 만들지 않는다.

| 파일 | 기준 입력 |
| --- | --- |
| `dispatch-v1.bin`, `dispatch-v2.bin` | `OrderQuerySourceCodecTest.input(version)`으로 만든 단일 주문, correlation ID 99 |
| `result-v1.bin`, `result-v2.bin` | 같은 주문의 매칭 결과, correlation ID 83 |
| `source-funds.bin` | 자금 역할의 `OrderQuerySourceCodecTest.metadata()` 응답 |
| `compact-v2.bin` | `SplitResultDeliveryCodecTest.compactResults(64)`를 계약 2로 묶은 결과, correlation ID 91, 프레임 한도 2,700바이트 |

앞의 5개 파일은 복원한 값과 다시 인코딩한 바이트를 대조한다. 압축 프레임은 압축을 푼 바이트와 주문별 결과 64건의 값과 순서를 대조한다.
