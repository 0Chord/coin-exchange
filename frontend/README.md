# 업이더 현물 거래 화면

BTC-USDT의 최근 정산 체결가, 공개 호가, 봉을 조회한다. 처음에는 기존 HTTP API를 사용하고 이후 호가와 봉은 #243의 WebSocket 최신 스냅샷으로 갱신한다.

## 화면 구성

React와 Vite를 사용한다. `MarketPage`에서 시세 연결을 열고 차트, 호가, 최근 체결가 컴포넌트에 조회 결과를 전달한다. 각 컴포넌트는 전달받은 값으로 화면을 그리며, `market-data.ts`에서 구독 전환과 재시도를 맡는다. 같은 화면에 컴포넌트를 여러 개 배치할 때는 `idPrefix`를 다르게 지정할 수 있다.

개발 계정을 설정하면 같은 화면에서 지정가와 시장가 매수·매도, 잔량 취소, 내 주문, 체결별 수수료와 잔고를 확인할 수 있다. 지정가는 GTC, IOC, FOK, GTD를 지원하고, 시장가 매수는 수수료를 포함한 USDT 예산으로 주문한다. 거래 화면은 기존 WAS의 HTTP API를 사용한다. 주문 접수, 조회 반영, 잔량 반환은 각각 서버가 알려 준 상태로 표시한다.

## 실행

Node.js 22.12 이상인 22 LTS 또는 24 이상을 사용한다.

```sh
npm ci
npm run dev
```

Vite 개발 서버는 `/api/trading/v3`의 HTTP와 WebSocket을 `http://localhost:8080`으로 전달한다. 다른 주소로 실행한 WAS를 사용하려면 `TRADING_API_ORIGIN`을 지정한다.

```sh
TRADING_API_ORIGIN=http://127.0.0.1:8180 npm run dev
npm run build
```

배포 시 `dist/`를 정적으로 제공하고, 브라우저와 같은 출처에서 `/api/trading/v3`의 HTTP와 WebSocket 업그레이드를 WAS에 전달한다.

### 개발 계정으로 주문하기

거래용 WAS에 BTC-USDT 마켓 설정 버전 1과 초기 자금이 준비된 개발 계정을 연결한다. 브라우저용 무인증 거래 화면은 `VITE_TRADING_DEMO_USER_ID`를 지정한 실행과 빌드에서 열린다. 한 개발 계정은 한 브라우저에서 요청 채널 0을 처음 발급받아 사용한다. 이후에는 같은 브라우저와 주소에 저장된 거래 기록으로 재개한다.

```sh
VITE_TRADING_DEMO_USER_ID=buyer TRADING_API_ORIGIN=http://127.0.0.1:8180 npm run dev
```

시장가 주문을 확인할 환경에는 마켓 가격 보호 설정을 준비한다. 주문이나 취소 응답을 받지 못하면 화면의 **같은 요청 다시 보내기**로 저장된 요청을 이어간다. 첫 채널 발급 응답까지 유실됐거나 브라우저 저장 정보가 없어 기존 순번을 확인할 수 없으면 주문이 차단된다. 해당 개발 계정의 채널 상태를 확인하거나 새 개발 계정으로 시작한다.

## 확인

```sh
npx playwright install chromium
npm test
```

브라우저 테스트는 테스트용 HTTP·WebSocket 서버에 Vite 프록시를 거쳐 접속한다. 공개 시세, 주문 유형별 입력, 응답 유실 뒤 같은 요청 재전송, 잔량 반환, 주문·체결 커서와 확정 수수료 0 표시를 검사한다. 화면 크기별 캡처는 `playwright-report/`에서 확인할 수 있다.
