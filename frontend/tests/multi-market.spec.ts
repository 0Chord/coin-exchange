import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import type { Market } from "../src/market-catalog";

const fixture = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_FIXTURE_PORT ?? 17843);
const app = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_TRADING_CLIENT_PORT ?? 17845);
const fixtureVersion = "9007199254740993";
const marketOrderPath = "/api/trading/v3/markets/SUI-USDT/orders";
const originalBtcOrderPath = "/api/trading/v3/markets/BTC-USDT/orders";
const cancelPath = marketOrderPath + "/O2" + "1".padStart(32, "0") + "/cancel";

const markets = [
  { marketId: "BTC-USDT", baseAssetId: "BTC", quoteAssetId: "USDT", baseAssetScale: 8, quoteAssetScale: 6,
    priceTick: "5", quantityStep: "20000000", marketOrderEnabled: true },
  { marketId: "SUI-BTC", baseAssetId: "SUI", quoteAssetId: "BTC", baseAssetScale: 9, quoteAssetScale: 8,
    priceTick: "10", quantityStep: "100000000", marketOrderEnabled: true },
  { marketId: "SUI-KRW", baseAssetId: "SUI", quoteAssetId: "KRW", baseAssetScale: 9, quoteAssetScale: 0,
    priceTick: "100", quantityStep: "10000000", marketOrderEnabled: false },
  { marketId: "SUI-USDT", baseAssetId: "SUI", quoteAssetId: "USDT", baseAssetScale: 9, quoteAssetScale: 6,
    priceTick: "1000", quantityStep: "1000000", marketOrderEnabled: true },
  { marketId: "ZETA-USDT", baseAssetId: "ZETA", quoteAssetId: "USDT", baseAssetScale: 4, quoteAssetScale: 6,
    priceTick: "100", quantityStep: "100", marketOrderEnabled: false },
] satisfies Market[];

async function control(request: APIRequestContext, endpoint: "/__fixture" | "/__trade-fixture", data?: object) {
  const response = data ? await request.post(fixture + endpoint, { data }) : await request.get(fixture + endpoint);
  expect(response.ok()).toBe(true);
  return response.json();
}

function catalog(request: APIRequestContext, configurationVersion = fixtureVersion, code?: string) {
  return control(request, "/__fixture", { op: "setCatalog", catalog: { configurationVersion, markets }, code });
}

function selector(page: Page) {
  return page.getByLabel("마켓 선택");
}

function orderEntry(page: Page) {
  return page.getByRole("region", { name: "주문 입력" });
}

function retry(page: Page) {
  return page.getByRole("button", { name: "같은 요청 다시 보내기" });
}

type TradeCall = { path: string; payload?: string };

test.beforeEach(async ({ request }) => {
  await control(request, "/__fixture", { op: "reset" });
  await control(request, "/__trade-fixture", { op: "reset" });
});

test.afterEach(async ({ request }) => {
  await control(request, "/__fixture", { op: "reset" });
});

test("refreshes the catalog and keeps one socket with the selected market across late frames and reconnect", async ({ page, request }) => {
  await catalog(request, fixtureVersion, "QUERY_NOT_READY");
  await page.goto("/");
  await expect(page.getByText("마켓 목록을 준비하고 있습니다.")).toBeVisible();
  await expect(selector(page)).toHaveCount(0);
  await expect(page).toHaveTitle("업이더");

  await catalog(request);
  await page.getByRole("button", { name: "다시 불러오기" }).click();
  await expect(selector(page).locator("option")).toHaveText(["BTC/USDT", "SUI/BTC", "SUI/KRW", "SUI/USDT", "ZETA/USDT"]);
  await expect(page).toHaveTitle("BTC/USDT | 업이더");
  await expect(page.locator("#best-bid")).toHaveText("67,248.40");

  let finishOldRequest = () => {};
  let oldRequestSeen = () => {};
  const blockedRequest = new Promise<void>((resolve) => { finishOldRequest = resolve; });
  const oldRequest = new Promise<void>((resolve) => { oldRequestSeen = resolve; });
  await page.route("**/BTC-USDT/candles?interval=5m&count=60", async (route) => {
    oldRequestSeen();
    await blockedRequest;
    await route.fulfill({ json: {
      code: "CANDLES_FOUND",
      interval: "5m",
      asOfSettlementResultSequence: 1000,
      sourceSettlementResultSequence: 1000,
      candles: [],
    } }).catch(() => {});
  });
  await page.getByRole("button", { name: "5분", exact: true }).click();
  await oldRequest;
  const firstMarket = (await control(request, "/__fixture")).subscriptionRequests.at(-1);
  expect(firstMarket).toMatchObject({ marketId: "BTC-USDT" });
  try {
    await selector(page).selectOption("SUI-BTC");
    await expect(page).toHaveTitle("SUI/BTC | 업이더");
    await expect(page.locator("#best-bid")).toHaveText("0.0125");
    await expect(page.locator("#last-price")).toHaveText("0.0125");
    await expect(page.locator("#chart-readout")).toContainText("0.0125");
    await control(request, "/__fixture", { op: "frame", frame: {
      type: "snapshot", subscriptionId: firstMarket.id, topic: "orderBook", state: "ready",
      asOfMatchingResultSequence: "999999", bids: [{ price: "99999999", quantity: "1000000000" }], asks: [],
    } });
  } finally {
    finishOldRequest();
  }

  await expect(page.locator("#best-bid")).toHaveText("0.0125");
  await expect(page.locator("#chart-readout")).toContainText("0.0125");
  const before = await control(request, "/__fixture");
  expect(before.connections).toBe(1);
  expect(before.subscriptionRequests.at(-1)).toMatchObject({ marketId: "SUI-BTC", interval: "5m" });

  await control(request, "/__fixture", { op: "disconnect" });
  await expect.poll(async () => (await control(request, "/__fixture")).subscriptions).toBe(before.subscriptions + 1);
  await expect(page.locator("#book-status")).toHaveAttribute("data-status", "ready");
  await expect(page.locator("#best-bid")).toHaveText("0.0125");
  expect((await control(request, "/__fixture")).subscriptionRequests.at(-1)).toMatchObject({ marketId: "SUI-BTC", interval: "5m" });

  await control(request, "/__fixture", { op: "emptyMarket", marketId: "ZETA-USDT" });
  await selector(page).selectOption("ZETA-USDT");
  await expect(page.getByText("체결 없음")).toBeVisible();
  await expect(page.getByText("표시할 호가가 없습니다.")).toBeVisible();
  await expect(page.locator("#chart-status")).toHaveAttribute("data-status", "ready");

  for (const width of [1440, 1024, 390, 320]) {
    await page.setViewportSize({ width, height: 768 });
    await selector(page).selectOption("SUI-KRW");
    await expect(page.locator("#last-price")).toHaveText("2,400");
    await expect(page.locator(".last-price")).toContainText("KRW");
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
  }
});

test("retries the original market path and exact order and cancel token across market and version changes", async ({ page, request }) => {
  await catalog(request);
  await control(request, "/__trade-fixture", {
    op: "reset", loseOrder: true, loseCancel: true, configurationVersion: fixtureVersion,
  });
  await page.goto(app);
  const form = orderEntry(page);
  const submit = form.getByRole("button", { name: "매수 주문", exact: true });
  await selector(page).selectOption("SUI-BTC");
  await expect(form.locator(".trade-number").first()).toContainText("BTC");
  await form.getByLabel("주문 가격").fill("0.011");
  await selector(page).selectOption("SUI-KRW");
  await expect(form.getByLabel("주문 가격")).toHaveValue("");
  await expect(form.locator(".trade-number").first()).toContainText("KRW");
  await expect(form.getByRole("button", { name: "시장가", exact: true })).toBeDisabled();
  await form.getByLabel("주문 가격").fill("2401");
  await form.getByLabel("주문 수량").fill("3");
  await submit.click();
  await expect(form.getByText("마켓의 호가 간격에 맞춰 가격을 입력하세요.")).toBeVisible();

  await selector(page).selectOption("SUI-USDT");
  await expect(form.locator(".trade-number").first()).toContainText("USDT");
  await form.getByLabel("주문 가격").fill("2.001");
  await form.getByLabel("주문 수량").fill("3");
  await submit.click();
  await expect(retry(page)).toBeVisible();

  const nextVersion = "9007199254740994";
  await catalog(request, nextVersion);
  await control(request, "/__trade-fixture", { op: "configurationVersion", value: nextVersion });
  await selector(page).selectOption("SUI-KRW");
  await page.reload();
  await expect(selector(page)).toHaveValue("SUI-KRW");
  await retry(page).click();
  await expect.poll(async () => (await control(request, "/__trade-fixture")).retiredThrough).toBe(1);
  const detail = page.getByRole("region", { name: "주문 상세" });
  await expect(detail.getByText("2.001 USDT")).toBeVisible();
  await detail.getByRole("button", { name: "잔량 취소", exact: true }).click();
  await expect(retry(page)).toBeVisible();

  await catalog(request, nextVersion, "QUERY_NOT_READY");
  await page.reload();
  await expect(page.getByText("마켓 목록을 준비하고 있습니다.")).toBeVisible();
  await retry(page).click();
  await expect.poll(async () => (await control(request, "/__trade-fixture")).retiredThrough).toBe(2);
  await catalog(request, nextVersion);
  await page.getByRole("button", { name: "다시 불러오기" }).click();
  await expect(page.getByText("예약금 반환 완료", { exact: true })).toBeVisible();

  const result = await control(request, "/__trade-fixture");
  const commands = (result.calls as TradeCall[]).filter(({ payload }) => payload);
  expect(commands.map(({ path }) => path)).toEqual([
    "/api/trading/v3/channels/0/epoch",
    marketOrderPath,
    marketOrderPath,
    "/api/trading/v3/channels/0/ack",
    cancelPath,
    cancelPath,
    "/api/trading/v3/channels/0/ack",
  ]);
  expect(commands[1].payload).toContain('"price":2001000');
  expect(commands[1].payload).toContain('"quantity":3000000000');
  expect(commands[1].payload).toContain('"expectedConfigurationVersion":' + fixtureVersion);
  expect(commands[1].payload).toBe(commands[2].payload);
  expect(commands[4].payload).toContain('"expectedConfigurationVersion":' + nextVersion);
  expect(commands[4].payload).toBe(commands[5].payload);
  expect({ booked: result.booked, returned: result.returned }).toEqual({ booked: 1, returned: 1 });
});

test("migrates a saved BTC request and preserves its account channel in a newly selected market", async ({ page, request }) => {
  await catalog(request, "1");
  await control(request, "/__trade-fixture", { op: "reset", loseOrder: true });
  await page.goto(app);
  const form = orderEntry(page);
  await form.getByLabel("주문 가격").fill("100");
  await form.getByLabel("주문 수량").fill("3");
  await form.getByRole("button", { name: "매수 주문", exact: true }).click();
  await expect(retry(page)).toBeVisible();

  const local = await page.evaluate(() => {
    const currentKey = "upether:trading:v2:browser-buyer:0";
    const legacyKey = "upether:trading:v1:BTC-USDT:browser-buyer";
    const session = JSON.parse(localStorage.getItem(currentKey) ?? "null");
    const body = session.pending.body;
    delete session.pending.marketId;
    localStorage.removeItem(currentKey);
    localStorage.setItem(legacyKey, JSON.stringify(session));
    localStorage.setItem("upether:market", "SUI-KRW");
    return body;
  });

  await page.reload();
  await expect(selector(page)).toHaveValue("SUI-KRW");
  await retry(page).click();
  await expect.poll(async () => (await control(request, "/__trade-fixture")).retiredThrough).toBe(1);
  const calls = (await control(request, "/__trade-fixture")).calls as TradeCall[];
  expect(calls.filter(({ path, payload }) => path === originalBtcOrderPath && payload).map(({ payload }) => payload)).toEqual([local, local]);
  const session = await page.evaluate(() => ({
    legacy: localStorage.getItem("upether:trading:v1:BTC-USDT:browser-buyer"),
    current: JSON.parse(localStorage.getItem("upether:trading:v2:browser-buyer:0") ?? "null"),
  }));
  expect(session.legacy).toBeNull();
  expect(session.current).toMatchObject({ epoch: "1", nextSequence: "2", lastOrder: { marketId: "BTC-USDT" } });
});

test("refreshes a rejected new command's configuration without changing its unused sequence", async ({ page, request }) => {
  await catalog(request, "1");
  await control(request, "/__trade-fixture", { op: "reset", configurationVersion: "2" });
  await page.goto(app);
  await selector(page).selectOption("SUI-USDT");
  await catalog(request, "2");

  const form = orderEntry(page);
  const submit = form.getByRole("button", { name: "매수 주문", exact: true });
  await form.getByLabel("주문 가격").fill("2.001");
  await form.getByLabel("주문 수량").fill("1");
  await submit.click();
  await expect(form.getByText("마켓 설정이 바뀌었습니다.", { exact: false })).toBeVisible();
  await expect(retry(page)).toHaveCount(0);
  await expect(form.getByLabel("주문 가격")).toHaveValue("");
  expect((await control(request, "/__trade-fixture")).booked).toBe(0);

  await form.getByLabel("주문 가격").fill("2.001");
  await form.getByLabel("주문 수량").fill("1");
  await submit.click();
  await expect.poll(async () => (await control(request, "/__trade-fixture")).retiredThrough).toBe(1);
  const calls = (await control(request, "/__trade-fixture")).calls as TradeCall[];
  const orders = calls.filter(({ path, payload }) => path === marketOrderPath && payload);
  expect(orders.map(({ payload }) => {
    const { sequence, expectedConfigurationVersion } = JSON.parse(payload ?? "");
    return [sequence, expectedConfigurationVersion];
  })).toEqual([[1, 1], [1, 2]]);
});

test("resubscribes after an intermediate market was accepted and the latest change was rejected", async ({ page, request }) => {
  await catalog(request);
  const requests: { subscriptionId: string; marketId: string }[] = [];
  await page.routeWebSocket("**/market-data/ws", (socket) => {
    socket.onMessage((message) => {
      const change = JSON.parse(message.toString());
      requests.push(change);
      if (requests.length === 2) return;
      if (requests.length === 3) {
        socket.send(JSON.stringify({ type: "subscribed", subscriptionId: requests[1].subscriptionId }));
        socket.send(JSON.stringify({
          type: "error", subscriptionId: change.subscriptionId, code: "marketCatalogUnavailable",
        }));
        return;
      }
      socket.send(JSON.stringify({ type: "subscribed", subscriptionId: change.subscriptionId }));
      socket.send(JSON.stringify({
        type: "snapshot", subscriptionId: change.subscriptionId, topic: "orderBook", state: "ready",
        asOfMatchingResultSequence: requests.length === 1 ? "150" : "200",
        bids: [{ price: "70000000000", quantity: "100000000" }], asks: [],
      }));
    });
  });

  await page.goto("/");
  await expect(page.locator("#best-bid")).toHaveText("70,000.00");
  await selector(page).selectOption("SUI-KRW");
  await expect.poll(() => requests.length).toBe(2);
  await selector(page).selectOption("BTC-USDT");
  await expect.poll(() => requests.map(({ marketId }) => marketId)).toEqual([
    "BTC-USDT", "SUI-KRW", "BTC-USDT", "BTC-USDT",
  ]);
  await expect(page.locator("#best-bid")).toHaveText("70,000.00");
});
