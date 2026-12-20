import { readFileSync } from "node:fs";
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";

const fixture = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_FIXTURE_PORT ?? 17843);
const app = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_TRADING_CLIENT_PORT ?? 17845);
type RegisteredMarket = {
  marketId: string; baseAssetId: string; quoteAssetId: string;
  baseQuantityScale: string; quoteAssetScale: string;
  priceTick: string; quantityStep: string; marketOrderProtectionBps?: string;
  orderRules: {
    bands: { fromInclusive: string; tick: string }[];
    minimumAmount: string; maximumAmount: string;
  };
};

const examples = readFileSync(new URL("../../engineering/examples/krw-markets.json", import.meta.url), "utf8");
const registered: RegisteredMarket[] = JSON.parse(examples, (_key, value, context?: { source: string }) =>
  typeof value === "number" ? context!.source : value,
);

function publicMarket(market: RegisteredMarket) {
  const { marketId, baseAssetId, quoteAssetId, priceTick, quantityStep } = market;
  const { minimumAmount, maximumAmount, bands } = market.orderRules;
  const priceBands = bands.filter(band => BigInt(band.tick) >= BigInt(priceTick));
  return {
    marketId, baseAssetId, quoteAssetId, priceTick, quantityStep,
    baseAssetScale: Number(market.baseQuantityScale), quoteAssetScale: Number(market.quoteAssetScale),
    marketOrderEnabled: market.marketOrderProtectionBps !== undefined,
    orderRules: { minimumAmount, maximumAmount, priceBands },
  };
}

const [btc, pepe] = registered.map(publicMarket);
const policy = pepe.orderRules;
const { priceBands } = policy;

async function catalog(request: APIRequestContext, markets: object[], configurationVersion = "1") {
  const response = await request.post(fixture + "/__fixture", {
    data: { op: "setCatalog", catalog: { configurationVersion, markets } },
  });
  expect(response.ok()).toBe(true);
}

async function trading(request: APIRequestContext, data?: object) {
  const response = data ? await request.post(fixture + "/__trade-fixture", { data }) : await request.get(fixture + "/__trade-fixture");
  expect(response.ok()).toBe(true);
  return response.json();
}

async function submissions(request: APIRequestContext): Promise<string[]> {
  const { calls } = await trading(request);
  return calls.filter((call: { path: string; payload?: string }) => call.payload && call.path.endsWith("/orders"))
    .map((call: { payload: string }) => call.payload);
}

async function screenshot(page: Page, name: string) {
  await page.evaluate(() => document.fonts.ready);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  const path = test.info().outputPath(name + ".png");
  await page.screenshot({ path, animations: "disabled", fullPage: true });
  await test.info().attach(name, { path, contentType: "image/png" });
}

test.beforeEach(async ({ request }) => {
  await request.post(fixture + "/__fixture", { data: { op: "reset" } });
  await catalog(request, [btc, pepe]);
  await trading(request, {
    op: "reset", scenario: "forms",
    balances: { BTC: "1000000000", PEPE: "16666666666666", KRW: "200000000000000000" },
  });
});

test.afterEach(async ({ request }) => {
  await request.post(fixture + "/__fixture", { data: { op: "reset" } });
});

test("rejects a policy identifier even if the price and quantity units are valid", async ({ page, request }) => {
  for (const orderRules of [undefined, policy]) {
    await catalog(request, [{ ...pepe, orderRules, orderPolicy: 1 }]);
    await page.goto(app);
    await expect(page.getByText("마켓 목록을 가져올 수 없습니다.")).toBeVisible();
    await expect(page.getByLabel("주문 가격")).toHaveCount(0);
  }
});

test("rejects malformed policies without falling back to a fixed market", async ({ page, request }) => {
  for (const orderRules of [
    null, { ...policy, id: "UNKNOWN" },
    { ...policy, minimumAmount: "7", maximumAmount: "6" },
    { ...policy, priceBands: [{ fromInclusive: "1", tick: "1" }, { fromInclusive: "15", tick: "2" }] },
    { ...policy, priceBands: [{ fromInclusive: "2", tick: "2" }] }, { ...policy, minimumAmount: undefined },
    { ...policy, minimumAmount: "0" }, { ...policy, maximumAmount: "9223372036854775808" },
    { ...policy, priceBands: Array.from({ length: 33 }, (_, i) => ({ fromInclusive: String(i + 1), tick: "1" })) },
    { ...policy, maximumAmount: "499999999999" }, { ...policy, maximumAmount: 100000000000000000 },
    { ...policy, priceBands: [] }, { ...policy, priceBands: [priceBands[1]] },
    { ...policy, priceBands: [priceBands[0], priceBands[2], priceBands[1]] },
    { ...policy, priceBands: [priceBands[0], priceBands[0]] },
    { ...policy, priceBands: [{ fromInclusive: "1", tick: "0" }] },
    { ...policy, priceBands: [priceBands[0], { fromInclusive: "1001", tick: "10" }] },
  ]) {
    await catalog(request, [{ ...pepe, orderRules }]);
    await page.goto(app);
    await expect(page.getByText("마켓 목록을 가져올 수 없습니다.")).toBeVisible();
    await expect(page.getByLabel("주문 가격")).toHaveCount(0);
  }
  await catalog(request, [{ ...pepe, orderRules: undefined }]);
  await page.goto(app);
  await page.getByLabel("주문 가격").fill("5001");
  await page.getByLabel("주문 수량").fill("1");
  await expect(page.getByText("주문 한도")).toHaveCount(0);
  await page.getByRole("button", { name: "매수 주문" }).click();
  await expect.poll(async () => (await trading(request)).booked).toBe(1);
});

test("uses the registered initial bands and limits for a non-KRW market", async ({ page, request }) => {
  const initial = {
    minimumAmount: "8000", maximumAmount: "100000",
    priceBands: [{ fromInclusive: "2", tick: "2" }, { fromInclusive: "10000", tick: "20" }],
  };
  const market = {
    marketId: "BTC-USDT", baseAssetId: "BTC", baseAssetScale: 0, quoteAssetId: "USDT", quoteAssetScale: 0,
    priceTick: "2", quantityStep: "1", marketOrderEnabled: false, orderRules: initial,
  };
  await catalog(request, [market]);
  await trading(request, { op: "reset", scenario: "forms", balances: { BTC: "100", USDT: "200000" } });
  await page.goto(app);
  const price = page.getByLabel("주문 가격");
  const submit = page.getByRole("button", { name: "매수 주문" });
  await price.fill("9998");
  await page.getByRole("button", { name: "한 호가 올리기" }).click();
  await expect(price).toHaveValue("10000");
  await page.getByRole("button", { name: "한 호가 올리기" }).click();
  await expect(price).toHaveValue("10020");
  await page.getByLabel("주문 수량").fill("1");
  await price.fill("7998");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("8,000 USDT 이상");
  await price.fill("100020");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("100,000 USDT 이하");
  expect(await submissions(request)).toHaveLength(0);
  await price.fill("8000");
  await submit.click();
  await expect.poll(async () => (await trading(request)).booked).toBe(1);
});

test("steps up and down across every price band and never silently rounds manual input", async ({ page, request }) => {
  await page.goto(app);
  const price = page.getByLabel("주문 가격");
  const up = page.getByRole("button", { name: "한 호가 올리기" });
  const down = page.getByRole("button", { name: "한 호가 내리기" });
  const submit = page.getByRole("button", { name: "매수 주문" });
  await price.fill("99.9");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("100 KRW 이상");
  await up.click();
  await expect(price).toHaveValue("100");
  await expect(down).toBeDisabled();
  await price.fill("5001");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("호가 간격은 5 KRW");
  await expect(price).toHaveValue("5001");
  await down.click();
  await expect(price).toHaveValue("5000");
  await up.click();
  await expect(price).toHaveValue("5005");
  await price.fill("100000000.00000001");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("호가 간격은 1,000 KRW");
  await price.fill("92233720000");
  await expect(up).toBeDisabled();
  await page.getByLabel("마켓 선택").selectOption("PEPE-KRW");
  await up.click();
  await expect(price).toHaveValue("0.00000001");
  await expect(down).toBeDisabled();
  for (const [below, boundary, above] of [
    ["0.00000999", "0.00001", "0.0000101"], ["0.0000999", "0.0001", "0.000101"],
    ["0.000999", "0.001", "0.00101"], ["0.00999", "0.01", "0.0101"],
    ["0.0999", "0.1", "0.101"], ["0.999", "1", "1.01"], ["9.99", "10", "10.1"],
    ["99.9", "100", "101"], ["4999", "5000", "5005"], ["9995", "10000", "10010"],
    ["49990", "50000", "50050"], ["99950", "100000", "100100"],
    ["499900", "500000", "500500"], ["999500", "1000000", "1001000"],
  ]) {
    await price.fill(below);
    await up.click();
    await expect(price).toHaveValue(boundary);
    await down.click();
    await expect(price).toHaveValue(below);
    await price.fill(boundary);
    await up.click();
    await expect(price).toHaveValue(above);
  }
  expect((await trading(request)).calls.some((call: { payload?: string }) => call.payload)).toBe(false);
});

test("validates both BTC limit sides including the first and last satoshi for all time-in-force choices", async ({ page, request }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(app);
  await page.getByLabel("주문 가격").fill("100000000");
  const quantity = page.getByLabel("주문 수량");
  await expect(page.getByText("호가 간격 1,000 KRW")).toBeVisible();
  await expect(page.locator(".trade-policy dd")).toHaveText([
    "0.00000001 BTC", "0.00005 BTC", "10 BTC", "5,000 ~ 1,000,000,000 KRW", "—",
  ]);
  await quantity.fill("0.00005");
  await expect(page.locator(".trade-total dd")).toHaveText("5,000 KRW");
  await expect(page.locator("#chart-plot .price-tick")).toHaveText(["99,999,000.00", "100,001,000.00"]);
  await screenshot(page, "btc-limit-desktop");
  let sequence = 0;
  for (const side of ["매수", "매도"]) {
    await page.getByRole("button", { name: side, exact: true }).click();
    const submit = page.getByRole("button", { name: side + " 주문" });
    for (const condition of ["GTC", "IOC", "FOK", "GTD"]) {
      await page.getByLabel("체결 조건").selectOption(condition);
      if (condition === "GTD") await page.getByLabel("만료 시각").fill("2035-06-01T09:00");
      await quantity.fill("0.00004999");
      await submit.click();
      await expect(page.getByRole("alert")).toContainText("5,000 KRW 이상");
      await quantity.fill("10.00000001");
      await submit.click();
      await expect(page.getByRole("alert")).toContainText("1,000,000,000 KRW 이하");
      const minimum = condition === "GTC" || condition === "IOC";
      await quantity.fill(minimum ? "0.00005" : "10");
      await submit.click();
      await expect.poll(async () => (await trading(request)).retiredThrough).toBe(++sequence);
      const payloads = await submissions(request);
      expect(payloads).toHaveLength(sequence);
      const payload = payloads.at(-1)!;
      expect(payload).toContain('"price":10000000000000000');
      expect(payload).toContain('"quantity":' + (minimum ? "5000" : "1000000000"));
      expect(payload).toContain('"timeInForce":"' + condition + '"');
      expect(payload.includes('"expiresAt"')).toBe(condition === "GTD");
    }
  }
});

test("keeps PEPE quantities integral, displays the exact notional and sends a 10^17 quantity on mobile", async ({ page, request }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(app);
  await page.getByLabel("마켓 선택").selectOption("PEPE-KRW");
  await page.getByRole("button", { name: "주문", exact: true }).click();
  const price = page.getByLabel("주문 가격");
  const quantity = page.getByLabel("주문 수량");
  const submit = page.getByRole("button", { name: "매수 주문" });
  await price.fill("0.00006");
  await expect(page.getByText("호가 간격 0.0000001 KRW")).toBeVisible();
  await expect(page.locator(".trade-policy dd")).toHaveText([
    "1 PEPE", "83,333,334 PEPE", "16,666,666,666,666 PEPE", "5,000 ~ 1,000,000,000 KRW", "—",
  ]);
  await quantity.fill("83333333.5");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("양의 정수");
  await quantity.fill("83333333");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("5,000 KRW 이상");
  await expect(page.locator(".trade-total dd")).toHaveText("4,999.99998 KRW");
  await screenshot(page, "pepe-below-minimum-mobile");
  await quantity.fill("16666666666667");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("1,000,000,000 KRW 이하");
  await quantity.fill("83333334");
  await expect(page.locator(".trade-total dd")).toHaveText("5,000.00004 KRW");
  await screenshot(page, "pepe-limit-mobile");
  await submit.click();
  await expect.poll(async () => (await trading(request)).retiredThrough).toBe(1);
  await quantity.fill("16666666666666");
  await expect(page.locator(".trade-total dd")).toHaveText("999,999,999.99996 KRW");
  await submit.click();
  await expect.poll(async () => (await trading(request)).retiredThrough).toBe(2);
  await page.setViewportSize({ width: 320, height: 800 });
  await price.fill("0.00000001");
  await quantity.fill("100000000000000001");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("1,000,000,000 KRW 이하");
  await quantity.fill("100000000000000000");
  await screenshot(page, "pepe-maximum-320");
  await submit.click();
  await expect.poll(async () => (await trading(request)).retiredThrough).toBe(3);
  const payloads = await submissions(request);
  expect(payloads).toHaveLength(3);
  expect(payloads[0]).toContain('"price":6000,"quantity":83333334');
  expect(payloads[1]).toContain('"quantity":16666666666666');
  expect(payloads[2]).toContain('"price":1,"quantity":100000000000000000');
  const historyQuantity = page.locator(".trade-order-amount").getByText("100,000,000,000,000,000 PEPE", { exact: true });
  await expect(historyQuantity).toBeVisible();
  expect(await historyQuantity.evaluate((element) => {
    const text = document.createRange();
    text.selectNodeContents(element);
    return new Set(Array.from(text.getClientRects()).filter((rect) => rect.width > 0).map((rect) => rect.top)).size;
  })).toBe(1);
  await screenshot(page, "pepe-history-320");
});

test("rounds the available quantity range inward to the catalog step and rejects an unaligned quantity", async ({ page, request }) => {
  await catalog(request, [{ ...pepe, marketId: "ALT-KRW", baseAssetId: "ALT", quantityStep: "10" }]);
  await page.goto(app);
  await page.getByLabel("주문 가격").fill("0.00006");
  await expect(page.locator(".trade-policy dd")).toHaveText([
    "10 ALT", "83,333,340 ALT", "16,666,666,666,660 ALT", "5,000 ~ 1,000,000,000 KRW", "—",
  ]);
  await page.getByLabel("주문 수량").fill("83333334");
  await page.getByRole("button", { name: "매수 주문" }).click();
  await expect(page.getByRole("alert")).toContainText("수량 간격");
  await expect(page.locator(".trade-total dd")).toHaveText("—");
  await page.getByLabel("주문 수량").fill("83333340");
  await expect(page.locator(".trade-total dd")).toHaveText("5,000.0004 KRW");
  await page.getByRole("button", { name: "매수 주문" }).click();
  await expect.poll(async () => (await trading(request)).retiredThrough).toBe(1);
  expect(await submissions(request)).toHaveLength(1);
});

test("checks a market buy's full fee-inclusive budget down to the last atom", async ({ page, request }) => {
  await page.goto(app);
  await page.getByRole("button", { name: "시장가", exact: true }).click();
  await expect(page.getByText("예산은 수수료를 포함한 최대 사용 금액입니다.")).toBeVisible();
  const budget = page.getByLabel("주문 예산");
  const submit = page.getByRole("button", { name: "매수 주문" });
  await budget.fill("4999.99999999");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("5,000 KRW 이상");
  await budget.fill("1000000000.00000001");
  await submit.click();
  await expect(page.getByRole("alert")).toContainText("1,000,000,000 KRW 이하");
  await budget.fill("5000");
  await submit.click();
  await expect.poll(async () => (await trading(request)).retiredThrough).toBe(1);
  await budget.fill("1000000000");
  await submit.click();
  await expect.poll(async () => (await trading(request)).retiredThrough).toBe(2);
  const payloads = await submissions(request);
  expect(payloads).toHaveLength(2);
  expect(payloads[0]).toContain('"quoteBudget":500000000000');
  expect(payloads[1]).toContain('"quoteBudget":100000000000000000');
  expect(payloads.every((payload) => payload.includes('"timeInForce":"IOC"'))).toBe(true);
});

test("leaves the sell decision to matching and shows the reference price and the full return only after settlement", async ({ page, request }) => {
  await trading(request, { op: "reset", scenario: "sell-out-of-range", balances: { BTC: "100000000", KRW: "0" } });
  await page.goto(app);
  await expect(page.locator("#best-bid")).toHaveText("100,000,000.00");
  await page.getByRole("button", { name: "시장가", exact: true }).click();
  await page.getByRole("button", { name: "매도", exact: true }).click();
  await expect(page.getByText(/매칭 시작 시 최우선 매수 호가/)).toBeVisible();
  await page.getByLabel("주문 수량").fill("0.00000001");
  await page.getByRole("button", { name: "매도 주문" }).click();
  const detail = page.getByRole("region", { name: "주문 상세" });
  await expect(detail.getByText("주문 금액이 허용 범위를 벗어남")).toBeVisible();
  await expect(detail.getByText("매칭 기준가").locator("..")).toContainText("100,000,000.00 KRW");
  await expect(detail.getByText("예약 수량 반환 대기")).toBeVisible();
  await expect(detail.getByText("반환 수량", { exact: true })).toHaveCount(0);
  await trading(request, { op: "finishReturn" });
  await expect(detail.getByText("예약 수량 반환 완료")).toBeVisible();
  await expect(detail.getByText("반환 수량", { exact: true }).locator("..")).toContainText("0.00000001 BTC");
  await screenshot(page, "btc-market-sell-return");
  const payloads = await submissions(request);
  expect(payloads).toHaveLength(1);
  expect(payloads[0]).toContain('"side":"SELL","orderType":"MARKET","timeInForce":"IOC","quantity":1');
});

test("replays the saved request verbatim and displays a server amount rejection after a catalog change", async ({ page, request }) => {
  await trading(request, { op: "reset", scenario: "amount-rejected", loseOrder: true });
  await page.goto(app);
  await page.getByRole("button", { name: "시장가", exact: true }).click();
  await page.getByLabel("주문 예산").fill("999999999.99999999");
  await page.getByRole("button", { name: "매수 주문" }).click();
  const retry = page.getByRole("button", { name: "같은 요청 다시 보내기" });
  await expect(retry).toBeVisible();
  await catalog(request, [{ ...btc, marketOrderEnabled: false }], "2");
  await page.reload();
  await expect(page.getByRole("button", { name: "시장가", exact: true })).toBeDisabled();
  await retry.click();
  await expect(page.getByText("주문 금액이 마켓의 허용 범위를 벗어났습니다.")).toBeVisible();
  await expect(retry).toHaveCount(0);
  expect(await trading(request)).toMatchObject({ retiredThrough: 1, booked: 0 });
  const payloads = await submissions(request);
  expect(payloads).toHaveLength(2);
  expect(payloads[0]).toContain('"quoteBudget":99999999999999999');
  expect(payloads[1]).toBe(payloads[0]);
});
