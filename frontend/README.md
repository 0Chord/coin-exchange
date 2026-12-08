# 업이더 공개 시세 화면

BTC-USDT의 최근 정산 체결가, 공개 호가, 봉을 조회한다. 처음에는 기존 HTTP API를 사용하고 이후 호가와 봉은 #243의 WebSocket 최신 스냅샷으로 갱신한다.

## 화면 구성

React와 Vite를 사용한다. `MarketPage`에서 시세 연결을 열고 차트, 호가, 최근 체결가 컴포넌트에 조회 결과를 전달한다. 각 컴포넌트는 전달받은 값으로 화면을 그리며, `market-data.ts`에서 구독 전환과 재시도를 맡는다. 같은 화면에 컴포넌트를 여러 개 배치할 때는 `idPrefix`를 다르게 지정할 수 있다.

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

## 확인

```sh
npx playwright install chromium
npm test
```

브라우저 테스트는 테스트용 HTTP·WebSocket 서버에 Vite 프록시를 거쳐 접속한다. 차트 1024px, 390px와 320px 및 모바일 호가 캡처는 `playwright-report/`에 남는다.
