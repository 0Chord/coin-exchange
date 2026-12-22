import { expect, test } from "@playwright/test";

const fixture = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_FIXTURE_PORT ?? 17843);
const app = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_TRADING_CLIENT_PORT ?? 17845);
const marketId = "BTC-USDT";
const userId = "browser-buyer";
const version = "9007199254740993";
const token = "test-credential-in-memory";
const market = {
  marketId, baseAssetId: "BTC", quoteAssetId: "USDT", baseAssetScale: 0, quoteAssetScale: 0,
  priceTick: "10", quantityStep: "1", marketOrderEnabled: false,
  rules: {
    marketRevision: version, status: "OPEN", assetsEnabled: true, entryStep: "4",
    priceBands: [{ fromInclusive: "10", tick: "10" }, { fromInclusive: "2000", tick: "100" }],
    limits: [{ orderType: "LIMIT", side: "BUY", allowed: ["GTC"], minimumAmount: "3000", maximumAmount: "6000" }],
  },
};
const catalog = { configurationVersion: "1", policyVersion: version, publicHash: "a".repeat(64), markets: [market] };

const precise = {
  ...market, priceTick: "1", baseAssetScale: 8, quoteAssetScale: 6, quantityStep: "100000000",
  rules: {
    ...market.rules, entryStep: "100000000", priceBands: [{ fromInclusive: "1", tick: "1" }],
    limits: [{ orderType: "LIMIT", side: "BUY", allowed: ["GTC"], minimumAmount: "1", maximumAmount: "9007199254740993" }],
  },
};

test.beforeEach(async ({ request }) => {
  await request.post(fixture + "/__fixture", { data: { op: "reset" } });
  await request.post(fixture + "/__trade-fixture", { data: { op: "reset" } });
});

test("authenticates private terms, requires explicit resubmission and preserves the bytes of a lost response", async ({ page }) => {
  let revision = "0";
  const submitted: string[] = [];
  const headers: (string | undefined)[] = [];
  await page.route("**/api/trading/v3/markets", (route) => route.fulfill({ json: catalog }));
  await page.route("**/api/trading/v3/me/markets/BTC-USDT/terms", (route) => {
    headers.push(route.request().headers().authorization);
    return route.fulfill({ json: {
      userId, marketId, configurationVersion: "1", marketRevision: version, memberRevision: revision, tierId: "VIP_4",
      makerFeePpm: revision === "0" ? "300" : "100", takerFeePpm: "500", scheduleVersion: "1",
      policyVersion: version, logPosition: "991",
    } });
  });
  await page.route("**/api/trading/v3/markets/BTC-USDT/orders", (route) => {
    const request = route.request();
    headers.push(request.headers().authorization);
    submitted.push(request.postData()!);
    const receipt = { userId, marketId, channel: 0, epoch: 1, sequence: 1 };
    if (submitted.length === 1) {
      revision = "1";
      return route.fulfill({ status: 409, json: { ...receipt, status: "NOT_SUBMITTED", reason: "POLICY_CHANGED" } });
    }
    if (submitted.length === 2) return route.abort();
    return route.fulfill({ status: 202, json: { ...receipt, status: "ACCEPTED", orderId: "O-1", admissionSequence: 1 } });
  });
  await page.goto(app);
  const submit = page.getByRole("button", { name: "매수 주문" });
  await expect(submit).toBeDisabled();
  await page.getByLabel("거래 인증 토큰").fill(token);
  await page.getByRole("button", { name: "거래 조건 조회" }).click();
  await expect(page.getByText("300 ppm")).toBeVisible();
  await page.getByLabel("주문 가격").fill("1001");
  await page.getByLabel("주문 수량").fill("4");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("호가 간격");
  await page.getByLabel("주문 가격").fill("1000");
  await page.getByLabel("주문 수량").fill("5");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("수량 간격");
  await page.getByLabel("주문 수량").fill("4");
  await submit.click();
  await expect(page.getByText("100 ppm")).toBeVisible();
  await expect(page.getByText(/주문 조건이 바뀌었습니다/)).toBeVisible();
  expect(submitted).toHaveLength(1);
  expect(JSON.parse(submitted[0])).toMatchObject({ expectedMarketRevision: version, expectedMemberRevision: "0", sequence: 1 });
  await submit.click();
  await page.getByRole("button", { name: "같은 요청 다시 보내기" }).click();
  await expect(page.getByText("주문 접수", { exact: true })).toBeVisible();
  expect(submitted).toHaveLength(3);
  expect(JSON.parse(submitted[1])).toMatchObject({ expectedMarketRevision: version, expectedMemberRevision: "1", sequence: 1 });
  expect(submitted[1]).toBe(submitted[2]);
  expect(headers.every((header) => header === "Bearer " + token)).toBe(true);
  expect(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]))).not.toContain(token);
});

test("validates a one-atom amount window above Number.MAX_SAFE_INTEGER and sends the exact approved amounts", async ({ page }) => {
  const submitted: string[] = [];
  const limits = [{ ...precise.rules.limits[0], minimumAmount: "9007199254740993" }];
  const markets = [{ ...precise, rules: { ...precise.rules, limits } }];
  await page.route("**/api/trading/v3/markets", (route) => route.fulfill({ json: { ...catalog, markets } }));
  await page.route("**/api/trading/v3/me/markets/BTC-USDT/terms", (route) => route.fulfill({ json: {
    userId, marketId, configurationVersion: "1", marketRevision: version, memberRevision: "0", tierId: "VIP_4",
    makerFeePpm: "300", takerFeePpm: "500", scheduleVersion: "1", policyVersion: version, logPosition: "991",
  } }));
  await page.route("**/api/trading/v3/markets/BTC-USDT/orders", (route) => {
    submitted.push(route.request().postData()!);
    return route.fulfill({ status: 202, json: {
      userId, marketId, channel: 0, epoch: 1, sequence: 1, status: "ACCEPTED", orderId: "O-3", admissionSequence: 1,
    } });
  });
  await page.goto(app);
  await page.getByLabel("거래 인증 토큰").fill(token);
  await page.getByRole("button", { name: "거래 조건 조회" }).click();
  await expect(page.getByText("300 ppm")).toBeVisible();
  const price = page.getByLabel("주문 가격");
  const submit = page.getByRole("button", { name: "매수 주문" });
  await page.getByLabel("주문 수량").fill("1");
  await price.fill("9007199254.740992");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("9,007,199,254.740993 USDT 이상");
  await price.fill("9007199254.740994");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("9,007,199,254.740993 USDT 이하");
  expect(submitted).toHaveLength(0);
  await price.fill("9007199254.740993");
  await submit.click();
  await expect(page.getByText("주문 접수", { exact: true })).toBeVisible();
  expect(submitted).toHaveLength(1);
  expect(submitted[0]).toContain('"price":9007199254740993,"quantity":100000000');
});

test("refreshes an applied revision without replacing the live order book stream", async ({ page, request }) => {
  const setCatalog = (value: unknown) => request.post(fixture + "/__fixture", {
    data: { op: "setCatalog", catalog: value },
  });
  await setCatalog({ ...catalog, markets: [precise] });
  await page.goto(app);
  await expect(page.getByLabel("거래 인증 토큰")).toBeVisible();
  await expect(page.locator("#book-status")).toHaveText("갱신 정상");
  await request.post(fixture + "/__fixture", {
    data: { op: "frame", frame: {
      type: "snapshot", topic: "orderBook", state: "ready", asOfMatchingResultSequence: "105",
      bids: [{ price: "9007199254740993", quantity: "100000000" }], asks: [],
    } },
  });
  const displayed = page.locator("#best-bid");
  await expect(displayed).toHaveText("9,007,199,254.740993");
  const revision = (BigInt(version) + 1n).toString();
  await setCatalog({
    ...catalog, publicHash: "b".repeat(64), policyVersion: revision,
    markets: [{
      ...precise, priceTick: "10",
      rules: { ...precise.rules, marketRevision: revision, status: "CANCEL_ONLY", entryStep: "200000000",
        priceBands: [{ fromInclusive: "10", tick: "10" }] },
    }],
  });
  await request.post(fixture + "/__fixture", {
    data: { op: "frame", frame: { type: "marketRevision", marketId, marketRevision: revision } },
  });
  await expect(page.getByText("신규 주문이 중지된 마켓입니다.")).toBeVisible();
  await expect(page.locator("#book-status")).toHaveText("갱신 정상");
  await expect(displayed).toHaveText("9,007,199,254.740993");
  const observations = await (await request.get(fixture + "/__fixture")).json();
  expect(observations.subscriptions).toBe(1);
  expect(observations.connections).toBe(1);
  await request.post(fixture + "/__fixture", { data: { op: "reset" } });
});

test("supports authenticated orders before the first applied policy and clears private data at sign-out", async ({ page }) => {
  await page.route("**/api/trading/v3/orders?*", (route) => {
    if (route.request().headers().authorization !== "Bearer " + token) return route.fulfill({ status: 401 });
    return route.fulfill({ json: { code: "ORDER_LIST_FOUND", orders: [] } });
  });
  await page.goto(app);
  await page.getByLabel("거래 인증 토큰").fill(token);
  await page.getByRole("button", { name: "거래 조건 조회" }).click();
  await expect(page.getByRole("button", { name: "매수 주문" })).toBeEnabled();
  await expect(page.getByText("주문 내역이 없습니다.")).toBeVisible();
  await page.getByRole("button", { name: "인증 해제" }).click();
  await expect(page.getByText("주문 내역이 없습니다.")).not.toBeVisible();
  await expect(page.getByRole("button", { name: "매수 주문" })).toBeDisabled();
});

test("reuses a confirmed unused sequence during preparation and keeps a prior unknown result pending", async ({ page }) => {
  const submitted: string[] = [];
  await page.route("**/api/trading/v3/markets", (route) => route.fulfill({ json: catalog }));
  await page.route("**/api/trading/v3/me/markets/BTC-USDT/terms", (route) => route.fulfill({ json: {
    userId, marketId, configurationVersion: "1", marketRevision: version, memberRevision: "0", tierId: "VIP_4",
    makerFeePpm: "300", takerFeePpm: "500", scheduleVersion: "1", policyVersion: version, logPosition: "991",
  } }));
  await page.route("**/api/trading/v3/markets/BTC-USDT/orders", (route) => {
    submitted.push(route.request().postData()!);
    const receipt = { userId, marketId, channel: 0, epoch: 1, sequence: 1 };
    if (submitted.length === 2) return route.abort();
    if (submitted.length < 4) {
      return route.fulfill({ status: 503, json: { ...receipt, status: "NOT_SUBMITTED", reason: "MARKET_PREPARING" } });
    }
    return route.fulfill({ status: 202, json: { ...receipt, status: "ACCEPTED", orderId: "O-2", admissionSequence: 1 } });
  });
  await page.goto(app);
  await page.getByLabel("거래 인증 토큰").fill(token);
  await page.getByRole("button", { name: "거래 조건 조회" }).click();
  await expect(page.getByText("300 ppm")).toBeVisible();
  await page.getByLabel("주문 가격").fill("1000");
  await page.getByLabel("주문 수량").fill("4");
  const submit = page.getByRole("button", { name: "매수 주문" });
  const retry = page.getByRole("button", { name: "같은 요청 다시 보내기" });
  await submit.click();
  await expect(page.getByText(/마켓 거래를 준비하고 있습니다/)).toBeVisible();
  await expect(submit).toBeEnabled();
  await expect(retry).not.toBeVisible();
  expect(submitted).toHaveLength(1);
  await page.getByLabel("주문 가격").fill("1010");
  await submit.click();
  await retry.click();
  await expect(retry).toBeEnabled();
  await expect(submit).toBeDisabled();
  await retry.click();
  await expect(page.getByText("주문 접수", { exact: true })).toBeVisible();
  expect(submitted.map((body) => JSON.parse(body).sequence)).toEqual([1, 1, 1, 1]);
  expect(submitted[0]).not.toBe(submitted[1]);
  expect(new Set(submitted.slice(1)).size).toBe(1);
});
