import { setTimeout as delay } from "node:timers/promises";
import { expect, test, type APIRequestContext } from "@playwright/test";

const fixture = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_FIXTURE_PORT ?? 17843) + "/__fixture";

async function control(request: APIRequestContext, body?: object) {
  const result = body ? await request.post(fixture, { data: body }) : await request.get(fixture);
  expect(result.ok()).toBeTruthy();
  return result.json();
}

const exactPrice = "9007199254740993";
const exactPriceText = "9,007,199,254.740993";
const initialBook = {
  type: "snapshot",
  topic: "orderBook",
  state: "ready",
  asOfMatchingResultSequence: "103",
  bids: [{ price: "67248400000", quantity: "7400000" }],
  asks: [],
};
const initialCandle = {
  startedAt: "2026-12-07T05:32:00Z",
  open: "67248000000",
  high: "67248600000",
  low: "67247900000",
  close: "67248400000",
  volume: "7400000",
};
const candleFrame = {
  type: "snapshot",
  topic: "candles",
  state: "lagging",
  interval: "1m",
  from: "2026-12-07T04:33:00Z",
  to: "2026-12-07T05:33:00Z",
  asOfSettlementResultSequence: "10",
  sourceSettlementResultSequence: "11",
  candles: [initialCandle],
};

test.beforeEach(async ({ request }) => {
  await control(request, { op: "reset" });
});

test("retries the latest trade for the same settlement after a transient 503", async ({ page, request }) => {
  await control(request, { op: "pauseSnapshots", enabled: true });
  let reads = 0;
  let allowRecovery = () => {};
  const recovery = new Promise<void>((resolve) => { allowRecovery = resolve; });
  await page.route("**/trades/latest", async (route) => {
    reads++;
    if (reads === 1) {
      await route.continue();
    } else if (reads === 2) {
      await route.fulfill({ status: 503, json: { code: "QUERY_UNAVAILABLE" } });
    } else {
      await recovery;
      await route.fulfill({ json: {
        code: "LATEST_SETTLED_TRADE",
        asOfSettlementResultSequence: 11,
        trade: { price: 100000000, settledAt: "2026-12-07T05:32:38Z" },
      } });
    }
  });

  await page.goto("/");
  await expect(page.locator("#last-price")).toHaveText("67,248.60");
  await expect.poll(async () => (await control(request)).subscribers).toBe(1);
  const failed = page.waitForResponse((response) => response.url().endsWith("/trades/latest") && response.status() === 503);
  await control(request, { op: "frame", frame: { ...candleFrame, state: "ready", asOfSettlementResultSequence: "11" } });
  try {
    await (await failed).finished();
    await expect(page.locator("#last-price")).toHaveText("67,248.60");
    await expect.poll(() => reads).toBe(3);
  } finally {
    allowRecovery();
  }
  await expect(page.locator("#last-price")).toHaveText("100.00");
  await expect(page.locator("#settled-at")).toHaveText("05:32:38 UTC");
  expect((await control(request)).subscriptions).toBe(1);
});

test("retries the first price read and accepts a confirmed empty result without a chart update", async ({ page, request }) => {
  await control(request, { op: "pauseSnapshots", enabled: true });
  let reads = 0;
  await page.route("**/trades/latest", async (route) => {
    reads++;
    if (reads === 1) {
      await route.fulfill({ status: 503, json: { code: "QUERY_NOT_READY" } });
    } else {
      await route.fulfill({ json: { code: "NO_SETTLED_TRADE_AS_OF", asOfSettlementResultSequence: 10 } });
    }
  });

  const initialEmpty = page.waitForResponse((response) => response.url().endsWith("/trades/latest") && response.ok());
  await page.goto("/");
  await expect.poll(() => reads).toBe(2);
  await (await initialEmpty).finished();
  await expect(page.locator("#last-price")).toHaveText("—");
  await delay(1_100);
  expect(reads).toBe(2);
});

test("aborts a hung latest trade request and retries the same settlement", async ({ page, request }) => {
  await control(request, { op: "pauseSnapshots", enabled: true });
  let reads = 0;
  let abortedReads = 0;
  let releaseHungRead = () => {};
  const hungRead = new Promise<void>((resolve) => { releaseHungRead = resolve; });
  page.on("requestfailed", (failed) => {
    if (failed.url().endsWith("/trades/latest") && failed.failure()?.errorText === "net::ERR_ABORTED") abortedReads++;
  });
  await page.route("**/trades/latest", async (route) => {
    reads++;
    if (reads === 1) {
      await route.continue();
    } else if (reads === 2) {
      await hungRead;
      await route.abort().catch(() => {});
    } else {
      await route.fulfill({ json: {
        code: "LATEST_SETTLED_TRADE",
        asOfSettlementResultSequence: 11,
        trade: { price: 100000000, settledAt: "2026-12-07T05:32:38Z" },
      } });
    }
  });

  try {
    await page.goto("/");
    await expect(page.locator("#last-price")).toHaveText("67,248.60");
    await expect.poll(async () => (await control(request)).subscribers).toBe(1);
    await control(request, { op: "frame", frame: { ...candleFrame, state: "ready", asOfSettlementResultSequence: "11" } });
    await expect.poll(() => reads).toBe(2);
    await expect(page.locator("#last-price")).toHaveText("67,248.60");
    await expect(page.locator("#last-price")).toHaveText("100.00", { timeout: 9_000 });
    expect(abortedReads).toBe(1);
    expect(reads).toBe(3);
    expect((await control(request)).subscriptions).toBe(1);
  } finally {
    releaseHungRead();
  }
});

test("refreshes the latest trade after the first settlement and coalesces newer hints", async ({ page, request }) => {
  await control(request, { op: "pauseSnapshots", enabled: true });
  const fetches: number[] = [];
  let releaseFirst = () => {};
  let releaseCoalesced = () => {};
  const heldFirst = new Promise<void>((resolve) => { releaseFirst = resolve; });
  const heldCoalesced = new Promise<void>((resolve) => { releaseCoalesced = resolve; });
  const latestTrade = (sequence: number, price: string, settledAt: string) =>
    `{"code":"LATEST_SETTLED_TRADE","asOfSettlementResultSequence":${sequence},"trade":{"price":${price},"settledAt":"${settledAt}"}}`;
  await page.route("**/trades/latest", async (route) => {
    fetches.push(performance.now());
    let body: string;
    if (fetches.length === 1) {
      body = '{"code":"NO_SETTLED_TRADE_AS_OF","asOfSettlementResultSequence":10}';
    } else if (fetches.length === 2) {
      await heldFirst;
      body = latestTrade(11, "100000000", "2026-12-07T05:32:18Z");
    } else if (fetches.length === 3) {
      await heldCoalesced;
      body = latestTrade(13, exactPrice, "2026-12-07T05:32:58Z");
    } else if (fetches.length === 4) {
      await route.fulfill({ status: 503, json: { code: "QUERY_UNAVAILABLE" } });
      return;
    } else {
      body = latestTrade(12, "100000001", "2026-12-07T05:32:20Z");
    }
    await route.fulfill({ contentType: "application/json", body });
  });
  const publishSettlement = (sequence: number) => control(request, { op: "frame", frame: {
    ...candleFrame,
    state: "ready",
    asOfSettlementResultSequence: String(sequence),
    sourceSettlementResultSequence: String(sequence),
    candles: [{ ...initialCandle, close: String(67248000000 + sequence * 10000) }],
  } });

  const initialRead = page.waitForResponse("**/trades/latest");
  await page.goto("/");
  await initialRead;
  await expect(page.locator("#last-price")).toHaveText("—");
  await expect.poll(async () => (await control(request)).subscribers).toBe(1);
  await publishSettlement(11);
  try {
    await expect.poll(() => fetches.length).toBe(2);
    await publishSettlement(12);
    await publishSettlement(13);
    await expect(page.locator("#chart-readout")).toContainText("67,248.13");
    expect(fetches).toHaveLength(2);
    releaseFirst();
    await expect(page.locator("#last-price")).toHaveText("100.00");
  } finally {
    releaseFirst();
    releaseCoalesced();
  }
  await expect(page.locator("#last-price")).toHaveText(exactPriceText);
  await expect(page.locator("#settled-at")).toHaveText("05:32:58 UTC");
  expect(fetches[2] - fetches[1]).toBeGreaterThanOrEqual(900);

  for (const sequence of [14, 15]) {
    const response = page.waitForResponse("**/trades/latest");
    await publishSettlement(sequence);
    await (await response).finished();
    await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(resolve)));
    await expect(page.locator("#last-price")).toHaveText(exactPriceText);
    await expect(page.locator("#settled-at")).toHaveText("05:32:58 UTC");
  }
});

test("retains exact HTTP and WebSocket prices when old GETs and earlier sequences arrive late", async ({ page, request }) => {
  await page.setViewportSize({ width: 320, height: 820 });
  await control(request, { op: "pauseSnapshots", enabled: true });
  let release = () => {};
  const staleGet = new Promise<void>((resolve) => { release = resolve; });
  await page.route("**/trades/latest", (route) => route.fulfill({
    status: 200,
    contentType: "application/json",
    body: '{"code":"LATEST_SETTLED_TRADE","asOfSettlementResultSequence":11,"trade":{"price":' + exactPrice + ',"settledAt":"2026-12-07T05:32:18Z"}}',
  }));
  await page.route("**/order-book", async (route) => {
    await staleGet;
    await route.fulfill({
      json: { code: "ORDER_BOOK_FOUND", asOfMatchingResultSequence: 101,
        bids: [{ price: 67248400000, quantity: "7400000" }], asks: [] },
    });
  });
  await page.goto("/");
  await expect(page.locator("#last-price")).toHaveText(exactPriceText);
  expect(await page.locator(".last-price").evaluate((element) => {
    const digits = element.querySelector("strong")!.lastChild!;
    const range = document.createRange();
    range.selectNodeContents(digits);
    const last = range.getBoundingClientRect();
    const unit = element.querySelector("span")!.getBoundingClientRect();
    return unit.left >= last.right - 1 || unit.top >= last.bottom - 1;
  })).toBe(true);
  await expect.poll(async () => (await control(request)).subscribers).toBe(1);
  await control(request, { op: "frame", frame: initialBook });
  await expect(page.locator("#best-bid")).toHaveText("67,248.40");
  const received = page.waitForResponse("**/order-book");
  await control(request, { op: "frame", frame: {
    ...initialBook,
    asOfMatchingResultSequence: "105",
    bids: [{ price: exactPrice, quantity: exactPrice }],
  } });
  await expect(page.locator("#best-bid")).toHaveText(exactPriceText);
  release();
  await (await received).finished();
  await control(request, { op: "frame", frame: { ...initialBook, asOfMatchingResultSequence: "104" } });

  // An observed frame gives the older writes time to reach the UI before this assertion.
  await control(request, { op: "frame", frame: candleFrame });
  await expect(page.locator("#chart-status")).toHaveText("반영 지연");
  await expect(page.locator("#best-bid")).toHaveText(exactPriceText);
  expect((await control(request)).originMismatches).toBe(0);
  await page.getByRole("button", { name: "호가", exact: true }).click();
  await expect(page.locator("#bids .level.bid td").nth(1)).toHaveText("90,071,992.54740993");
  expect(await page.locator("#bids .level.bid td").evaluateAll((cells) =>
    cells.every((cell) => cell.scrollWidth <= cell.clientWidth && Array.from(cell.childNodes)
      .filter((node) => node.nodeType === Node.TEXT_NODE)
      .every((text) => {
        const range = document.createRange();
        range.selectNodeContents(text);
        return range.getClientRects().length === 1;
      })))).toBe(true);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(320);
  await control(request, { op: "frame", frame: { ...initialBook, asOfMatchingResultSequence: "106", bids: [] } });
  await expect(page.locator("#empty-book")).toBeVisible();
  await control(request, { op: "frame", frame: { type: "status", topic: "orderBook", state: "notReady" } });
  await expect(page.locator("#book-status")).toHaveText("준비 중");
  await expect(page.locator("#empty-book")).toBeHidden();
});

test("keeps the candle revision when its window advances and drops messages from a previous subscription", async ({ page, request }) => {
  await page.goto("/");
  await expect(page.locator("#chart-status")).toHaveText("갱신 정상");
  await control(request, { op: "frame", frame: candleFrame });
  await expect(page.locator("#chart-status")).toHaveText("반영 지연");
  await expect(page.locator("#chart-readout")).toContainText("67,248.40");

  const nextWindow = {
    ...candleFrame,
    from: "2026-12-07T04:34:00Z",
    to: "2026-12-07T05:34:00Z",
    candles: [{ ...initialCandle, startedAt: "2026-12-07T05:33:00Z", close: "67248500000" }],
  };
  await control(request, { op: "frame", frame: nextWindow });
  await expect(page.locator("#chart-readout")).toContainText("67,248.50");
  await expect(page.locator("#chart-readout")).toContainText("05:33");
  await control(request, { op: "frame", frame: {
    type: "status", topic: "candles", state: "notReady",
  } });
  await expect(page.locator("#chart-status")).toHaveText("준비 중");
  await expect(page.locator("#chart-readout")).toContainText("05:33");
  await page.getByRole("button", { name: "5분", exact: true }).click();
  await expect(page.getByRole("button", { name: "5분", exact: true })).toHaveAttribute("aria-pressed", "true");
  await expect(page.locator("#chart-readout")).toContainText("5분봉");
  await control(request, { op: "frame", frame: { ...candleFrame, subscriptionId: "s1" } });
  await control(request, { op: "frame", frame: { type: "status", topic: "orderBook", state: "unavailable" } });
  await expect(page.locator("#book-status")).toHaveText("조회 불가");
  await expect(page.locator("#chart-readout")).toContainText("5분봉");
  await expect(page.locator("#chart-status")).toHaveText("갱신 정상");

  await control(request, { op: "frame", frame: {
    ...candleFrame,
    interval: "5m",
    state: "ready",
    from: "2026-12-07T00:35:00Z",
    to: "2026-12-07T05:35:00Z",
    candles: [],
  } });
  await expect(page.locator("#empty-chart")).toHaveText("이 구간의 체결 내역이 없습니다.");
  await expect(page.locator("#chart-status")).toHaveText("갱신 정상");
});

test("shows the current candle window before the WebSocket snapshot arrives", async ({ page, request }) => {
  await control(request, { op: "pauseSnapshots", enabled: true });
  await page.clock.setFixedTime(new Date("2026-12-07T05:32:30Z"));
  await page.route("**/candles?interval=1m&count=60", (route) => route.fulfill({ json: {
    code: "CANDLES_FOUND",
    interval: "1m",
    asOfSettlementResultSequence: 10,
    sourceSettlementResultSequence: 10,
    candles: [{ ...initialCandle, startedAt: "2026-12-07T05:00:00Z" }],
  } }));

  await page.goto("/");
  await expect(page.locator("#chart-status")).toHaveText("갱신 정상");
  await expect(page.locator("#chart-plot [data-candle]")).toHaveCount(1);
  const timeLabels = page.locator("#chart-plot text.axis-text:not(.price-tick)");
  await expect(timeLabels.first()).toHaveText("04:33");
  await expect(timeLabels.last()).toHaveText("05:32");
  await expect(page.locator("#chart-readout")).toContainText("05:00");
});

test("keeps the server candle window when the HTTP response crosses a minute boundary", async ({ page, request }) => {
  await control(request, { op: "pauseSnapshots", enabled: true });
  await page.clock.setFixedTime(new Date("2026-12-07T05:32:59.950Z"));
  await page.route("**/candles?interval=1m&count=60", async (route) => {
    await page.clock.setFixedTime(new Date("2026-12-07T05:33:00.050Z"));
    await route.fulfill({ json: {
      code: "CANDLES_FOUND",
      interval: "1m",
      asOfSettlementResultSequence: 10,
      sourceSettlementResultSequence: 10,
      from: "2026-12-07T04:33:00Z",
      to: "2026-12-07T05:33:00Z",
      candles: [{ ...initialCandle, startedAt: "2026-12-07T04:33:00Z" }],
    } });
  });

  await page.goto("/");
  await expect(page.locator("#chart-status")).toHaveText("갱신 정상");
  const timeLabels = page.locator("#chart-plot text.axis-text:not(.price-tick)");
  await expect(timeLabels.first()).toHaveText("04:33");
  await expect(timeLabels.last()).toHaveText("05:32");
  await expect(page.locator("#chart-plot [data-candle]")).toHaveCount(1);
});

for (const width of [1024, 390, 320]) {
  test(`shows the actual chart axes and book columns within ${width}px`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width, height: 820 });
    await page.goto("/");
    await expect(page.locator("#chart-status")).toHaveText("갱신 정상");
    await page.evaluate(() => document.fonts.ready);
    const periodPositions = await page.locator("#periods button").evaluateAll((buttons) =>
      buttons.map((button) => button.getBoundingClientRect().top));
    expect(new Set(periodPositions).size).toBe(1);
    expect(await page.locator("#periods button").evaluateAll((buttons) => buttons.every((button) => {
      const range = document.createRange();
      range.selectNodeContents(button);
      const lines = range.getClientRects();
      return lines.length === 1 && lines[0].width <= button.clientWidth;
    }))).toBe(true);
    const priceLabels = await page.locator(".price-tick").allTextContents();
    expect(priceLabels.length).toBeGreaterThan(1);
    expect(priceLabels.every((label) => label?.endsWith(".00"))).toBe(true);
    expect(await page.locator("#chart-plot text").evaluateAll((labels) => labels.every((label) => {
      const text = label as SVGTextElement;
      const bounds = text.getBBox();
      const plotWidth = text.ownerSVGElement!.viewBox.baseVal.width;
      return bounds.x >= 0 && bounds.x + bounds.width <= plotWidth;
    }))).toBe(true);
    const image = await page.screenshot({ animations: "disabled", fullPage: true });
    await testInfo.attach(`upether-chart-${width}`, { body: image, contentType: "image/png" });

    if (width < 711) await page.getByRole("button", { name: "호가", exact: true }).click();
    await expect(page.locator("#book-status")).toBeVisible();
    await page.getByRole("button", { name: "10호가" }).click();
    await expect(page.locator(".level.ask")).toHaveCount(10);
    await expect(page.locator(".level.bid")).toHaveCount(10);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(width);
    expect(await page.locator(".level td").evaluateAll((cells) =>
      cells.every((cell) => cell.scrollWidth <= cell.clientWidth))).toBe(true);
    if (width < 711) {
      await testInfo.attach(`upether-book-${width}`, {
        body: await page.screenshot({ animations: "disabled", fullPage: true }),
        contentType: "image/png",
      });
    }
  });
}

test("keeps the mobile book depth and one subscription across panel switches", async ({ page, request }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto("/");
  await expect(page.locator("#chart-status")).toHaveText("갱신 정상");
  await expect.poll(async () => (await control(request)).subscriptions).toBe(1);

  await page.getByRole("button", { name: "호가", exact: true }).click();
  await page.getByRole("button", { name: "10호가", exact: true }).click();
  await expect(page.locator("#asks tr")).toHaveCount(10);
  await page.getByRole("button", { name: "차트", exact: true }).click();
  await expect(page.locator("#chart-plot [data-candle]").first()).toBeVisible();
  await page.getByRole("button", { name: "호가", exact: true }).click();

  await expect(page.getByRole("button", { name: "10호가", exact: true })).toHaveAttribute("aria-pressed", "true");
  await expect(page.locator("#asks tr")).toHaveCount(10);
  expect(await control(request)).toMatchObject({ connections: 1, subscriptions: 1 });
  await page.goto("about:blank");
  await expect.poll(async () => (await control(request)).connections).toBe(0);
});

test("keeps one active WebSocket over 60 seconds of period changes and reconnects", async ({ page, request }) => {
  test.setTimeout(85_000);
  const start = performance.now();
  await page.goto("/");
  await expect(page.locator("#chart-status")).toHaveText("갱신 정상");
  const firstDisplay = performance.now() - start;
  const stableAt = performance.now();
  for (const label of ["5분", "1시간", "주", "월"]) {
    const updateAt = performance.now();
    await page.getByRole("button", { name: label, exact: true }).click();
    await expect(page.locator("#chart-readout")).toContainText(label + "봉");
    expect((await control(request)).connections).toBe(1);
    const subscriptionCount = (await control(request)).subscriptions;
    await control(request, { op: "pauseSnapshots", enabled: true });
    await control(request, { op: "disconnect" });
    await expect(page.locator("#book-status")).toHaveText("다시 연결 중");
    await expect.poll(async () => (await control(request)).subscriptions).toBeGreaterThan(subscriptionCount);
    await control(request, { op: "frame", frame: initialBook });
    await expect(page.locator("#book-status")).toHaveText("갱신 정상");
    await control(request, { op: "pauseSnapshots", enabled: false });
    await expect.poll(async () => (await control(request)).connections).toBe(1);
    expect(await page.locator("[data-candle]").count()).toBeLessThanOrEqual(60);
    expect(await page.locator(".level.ask").count()).toBeLessThanOrEqual(10);
    expect(await page.locator(".level.bid").count()).toBeLessThanOrEqual(10);
    console.log(`${label} change and reconnect: ${Math.round(performance.now() - updateAt)}ms`);
    await delay(15_000);
    expect((await control(request)).connections).toBe(1);
  }
  for (const label of ["15분", "일", "연", "1분"]) {
    await page.getByRole("button", { name: label, exact: true }).click();
    await expect(page.locator("#chart-readout")).toContainText(label + "봉");
  }
  console.log(`Initial display: ${Math.round(firstDisplay)}ms; observed ${Math.round((performance.now() - stableAt) / 1000)}s of live WS`);
});
