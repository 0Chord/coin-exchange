import { expect, test, type APIRequestContext, type Page } from "@playwright/test";

const fixture = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_FIXTURE_PORT ?? 17843) + "/__trade-fixture";
const app = "http://127.0.0.1:" + (process.env.PLAYWRIGHT_TRADING_CLIENT_PORT ?? 17845);
const orderPath = "/api/trading/v3/markets/BTC-USDT/orders";
const epochPath = "/api/trading/v3/channels/0/epoch";
const ackPath = "/api/trading/v3/channels/0/ack";
const firstOrderId = "O2" + "1".padStart(32, "0");
const olderOrderId = "O2" + "4".padStart(32, "0");

type Call = { path: string; payload?: string; query?: Record<string, string> };
type Observations = { calls: Call[]; booked: number; returned: number; retiredThrough: number };

async function control(request: APIRequestContext, body?: object): Promise<Observations> {
  const response = body ? await request.post(fixture, { data: body }) : await request.get(fixture);
  expect(response.ok()).toBe(true);
  return response.json();
}

function orderEntry(page: Page) {
  return page.getByRole("region", { name: "주문 입력" });
}

function outcomeRetry(page: Page) {
  return page.getByRole("button", { name: "같은 요청 다시 보내기" });
}

async function expectBalance(page: Page, asset: string, available: string, reserved: string) {
  const balance = page.getByLabel(asset + " 잔고", { exact: true });
  await expect(balance.locator("dd")).toHaveText([available, reserved]);
}

test("the default public app does not query or offer demo trading", async ({ page, request }) => {
  await control(request, { op: "reset" });
  await page.goto("/");
  await expect(page.locator("#last-price")).toHaveText("67,248.60");
  await expect(orderEntry(page)).toHaveCount(0);
  expect((await control(request)).calls).toEqual([]);
});

test("a 504 and a lost cancel response replay unchanged after reload and return the balance once", async ({ page, request }) => {
  await control(request, { op: "reset", loseOrder: true, loseCancel: true, holdReturn: true });
  await page.goto(app);
  await expectBalance(page, "USDT", "1,000.00", "0.00");
  await expectBalance(page, "BTC", "0.000", "0.000");

  const form = orderEntry(page);
  await form.getByLabel("주문 가격").fill("100");
  await form.getByLabel("주문 수량").fill("3");
  const failed = page.waitForResponse((response) => new URL(response.url()).pathname === orderPath && response.status() === 504);
  await form.getByRole("button", { name: "매수 주문", exact: true }).click();
  await failed;
  await expect(outcomeRetry(page)).toBeVisible();
  await expect(form.getByRole("button", { name: "매수 주문", exact: true })).toBeDisabled();

  let report = await control(request);
  expect(report.booked).toBe(1);
  const commandsBeforeRetry = report.calls.filter((call) => call.payload);
  expect(commandsBeforeRetry.map(({ path }) => path)).toEqual([epochPath, orderPath]);
  expect(JSON.parse(commandsBeforeRetry[0].payload!)).toEqual({ userId: "browser-buyer", expectedEpoch: 0 });
  expect(JSON.parse(commandsBeforeRetry[1].payload!)).toMatchObject({
    side: "BUY", orderType: "LIMIT", timeInForce: "GTC", price: 100000000, quantity: 300000000,
    userId: "browser-buyer", channel: 0, epoch: 1, sequence: 1, expectedConfigurationVersion: 1,
  });
  expect(report.retiredThrough).toBe(0);

  await page.reload();
  await outcomeRetry(page).click();
  await expect.poll(async () => (await control(request)).retiredThrough).toBe(1);
  await expectBalance(page, "USDT", "700.00", "200.00");
  await expectBalance(page, "BTC", "1.000", "0.000");
  await page.getByRole("button", { name: "주문 상세 " + firstOrderId }).click();
  const detail = page.getByRole("region", { name: "주문 상세" });
  await expect(detail.getByText("부분 체결", { exact: true })).toBeVisible();
  await expect(detail.getByText("2.000 BTC", { exact: true })).toBeVisible();

  await page.getByRole("button", { name: "잔량 취소", exact: true }).click();
  await expect(outcomeRetry(page)).toBeVisible();
  report = await control(request);
  expect(report.returned).toBe(0);
  expect(report.retiredThrough).toBe(1);

  await page.reload();
  await outcomeRetry(page).click();
  await expect.poll(async () => (await control(request)).retiredThrough).toBe(2);
  const row = page.getByRole("button", { name: "주문 상세 " + firstOrderId });
  await row.click();
  await expect(page.getByText("예약금 반환 대기", { exact: true })).toBeVisible();
  await expectBalance(page, "USDT", "700.00", "200.00");

  await control(request, { op: "finishReturn" });
  await expect(page.getByText("예약금 반환 완료", { exact: true })).toBeVisible();
  await expectBalance(page, "USDT", "900.00", "0.00");
  await expectBalance(page, "BTC", "1.000", "0.000");
  await expect(page.getByRole("button", { name: "잔량 취소", exact: true })).toHaveCount(0);

  report = await control(request);
  const cancelPath = orderPath + "/" + firstOrderId + "/cancel";
  const commands = report.calls.filter((call) => call.payload);
  expect(commands.map(({ path }) => path)).toEqual([epochPath, orderPath, orderPath, ackPath, cancelPath, cancelPath, ackPath]);
  expect(commands[2].payload).toBe(commands[1].payload);
  expect(commands[5].payload).toBe(commands[4].payload);
  expect(JSON.parse(commands[4].payload!)).toEqual({
    userId: "browser-buyer", channel: 0, epoch: 1, sequence: 2, expectedConfigurationVersion: 1,
  });
  expect([commands[3], commands[6]].map((call) => JSON.parse(call.payload!).through)).toEqual([1, 2]);
  expect({ booked: report.booked, returned: report.returned }).toEqual({ booked: 1, returned: 1 });
});

test("a definitive first refusal lets the user correct the amount without advancing the sequence", async ({ page, request }) => {
  await control(request, { op: "reset", rejectNextOrder: true });
  await page.goto(app);
  const form = orderEntry(page);
  const submit = form.getByRole("button", { name: "매수 주문", exact: true });
  await form.getByLabel("주문 가격").fill("99");
  await form.getByLabel("주문 수량").fill("3");
  await submit.click();
  await expect(form.getByText("주문 조건과 입력값을 확인하세요.")).toBeVisible();
  await expect(outcomeRetry(page)).toHaveCount(0);
  const refused = await control(request);
  expect(refused.booked).toBe(0);
  expect(refused.calls.filter((call) => call.payload).map((call) => call.path)).toEqual([epochPath, orderPath]);

  await form.getByLabel("주문 가격").fill("100");
  await submit.click();
  await expect.poll(async () => (await control(request)).retiredThrough).toBe(1);
  const accepted = await control(request);
  expect(accepted.booked).toBe(1);
  const requests = accepted.calls.filter((call) => call.path === orderPath && call.payload);
  expect(requests.map((call) => {
    const { sequence, price } = JSON.parse(call.payload!);
    return { sequence, price };
  })).toEqual([{ sequence: 1, price: 99000000 }, { sequence: 1, price: 100000000 }]);
});

test("a later refusal cannot clear an earlier unknown outcome", async ({ page, request }) => {
  await control(request, { op: "reset", loseOrder: true });
  await page.goto(app);
  const form = orderEntry(page);
  await form.getByLabel("주문 가격").fill("100");
  await form.getByLabel("주문 수량").fill("3");
  await form.getByRole("button", { name: "매수 주문", exact: true }).click();
  await expect(outcomeRetry(page)).toBeEnabled();

  await control(request, { op: "rejectNextOrder" });
  const refused = page.waitForResponse((response) => new URL(response.url()).pathname === orderPath && response.status() === 400);
  await outcomeRetry(page).click();
  await refused;
  await expect(outcomeRetry(page)).toBeEnabled();
  await expect(form.getByRole("button", { name: "매수 주문", exact: true })).toBeDisabled();
  await page.reload();
  await expect(outcomeRetry(page)).toBeEnabled();

  const { booked, retiredThrough, calls } = await control(request);
  const requests = calls.filter((call) => call.payload);
  expect(requests.map((call) => call.path)).toEqual([epochPath, orderPath, orderPath]);
  expect(requests[2].payload).toBe(requests[1].payload);
  expect({ booked, retiredThrough }).toEqual({ booked: 1, retiredThrough: 0 });
});

test("each buy and sell form sends the matching GTC, IOC, FOK, GTD or market payload", async ({ page, request }) => {
  await control(request, { op: "reset", scenario: "forms" });
  await page.goto(app);
  const form = orderEntry(page);
  const close = "2030-07-01T12:34";
  const expiresAt = await page.evaluate((localTime) => new Date(localTime).toISOString(), close);
  const received: string[] = [];

  for (const [side, label] of [["BUY", "매수"], ["SELL", "매도"]] as const) {
    await form.getByRole("button", { name: label, exact: true }).click();
    await form.getByRole("button", { name: "지정가", exact: true }).click();
    for (const condition of ["GTC", "IOC", "FOK", "GTD"]) {
      await form.getByLabel("체결 조건").selectOption(condition);
      await form.getByLabel("주문 가격").fill("9007199254.740993");
      await form.getByLabel("주문 수량").fill("1.00000001");
      if (condition === "GTD") {
        await form.getByLabel("만료 시각").fill(close);
      } else {
        await expect(form.getByLabel("만료 시각")).toHaveCount(0);
      }
      await form.getByRole("button", { name: label + " 주문", exact: true }).click();
      await expect.poll(async () => (await control(request)).retiredThrough).toBe(received.length + 1);
      const submissions = (await control(request)).calls.filter((call) => call.path === orderPath && call.payload);
      const payload = submissions.at(-1)!.payload!;
      received.push(payload);
      expect(payload).toContain('"price":9007199254740993');
      expect(JSON.parse(payload)).toMatchObject({ side, orderType: "LIMIT", timeInForce: condition, quantity: 100000001 });
      expect(JSON.parse(payload).expiresAt).toBe(condition === "GTD" ? expiresAt : undefined);
      expect(JSON.parse(payload)).not.toHaveProperty("quoteBudget");
    }

    await form.getByRole("button", { name: "시장가", exact: true }).click();
    await expect(form.getByLabel("체결 조건")).toHaveCount(0);
    await expect(form.getByLabel("주문 가격")).toHaveCount(0);
    await expect(form.getByLabel("만료 시각")).toHaveCount(0);
    if (side === "BUY") {
      await expect(form.getByText("예산은 수수료를 포함한 최대 사용 금액입니다.")).toBeVisible();
      await expect(form.getByLabel("주문 수량")).toHaveCount(0);
      await form.getByLabel("주문 예산").fill("300.123456");
    } else {
      await expect(form.getByLabel("주문 예산")).toHaveCount(0);
      await form.getByLabel("주문 수량").fill("1.00000001");
    }
    await form.getByRole("button", { name: label + " 주문", exact: true }).click();
    await expect.poll(async () => (await control(request)).retiredThrough).toBe(received.length + 1);
    const submissions = (await control(request)).calls.filter((call) => call.path === orderPath && call.payload);
    const payload = submissions.at(-1)!.payload!;
    received.push(payload);
    const sent = JSON.parse(payload);
    expect(sent).toMatchObject({ side, orderType: "MARKET", timeInForce: "IOC" });
    expect(sent).not.toHaveProperty("price");
    if (side === "BUY") {
      expect(sent.quoteBudget).toBe(300123456);
      expect(sent).not.toHaveProperty("quantity");
    } else {
      expect(sent.quantity).toBe(100000001);
      expect(sent).not.toHaveProperty("quoteBudget");
    }
  }
  expect((await control(request)).booked).toBe(received.length);
});

test("shows exact order and fill cursors, separates pending settlement from a confirmed zero fee", async ({ page, request }) => {
  await control(request, { op: "reset", scenario: "history", catchingUp: true });
  await page.goto(app);
  await expect(page.getByLabel("USDT 잔고").getByText("잔고 조회 중")).toBeVisible();
  await expect(page.getByLabel("USDT 잔고").locator("dd")).toHaveCount(0);
  const sequence = "9007199254740993";
  const selected = "O2" + sequence.padStart(32, "0");

  await page.getByRole("button", { name: "주문 더 보기" }).click();
  await expect(page.getByRole("button", { name: "주문 상세 " + olderOrderId })).toBeVisible();
  await page.getByRole("button", { name: "주문 상세 " + selected }).click();
  await expect(page.getByText("확정 수수료 합계")).toBeVisible();
  const completeFill = page.getByRole("listitem").filter({ hasText: "TRADE-1" });
  await expect(completeFill.getByText("정산 완료", { exact: true })).toBeVisible();
  await expect(completeFill).toContainText("수수료 0.000 BTC");
  await page.getByRole("button", { name: "체결 더 보기" }).click();
  const pendingFill = page.getByRole("listitem").filter({ hasText: "TRADE-2" });
  await expect(pendingFill.getByText("정산 대기", { exact: true })).toBeVisible();
  await expect(pendingFill).not.toContainText("수수료");
  await page.getByRole("button", { name: "이전 체결" }).click();
  await expect(completeFill).toBeVisible();

  await control(request, { op: "catchingUp", enabled: false });
  await expectBalance(page, "USDT", "1,000.00", "0.00");
  const { calls } = await control(request);
  expect(calls).toEqual(expect.arrayContaining([
    expect.objectContaining({ path: "/api/trading/v3/orders", query: expect.objectContaining({
      userId: "browser-buyer", beforeAdmissionSequence: sequence,
    }) }),
    expect.objectContaining({ path: orderPath + "/" + selected, query: expect.objectContaining({ minAdmissionSequence: sequence }) }),
    expect.objectContaining({ path: orderPath + "/" + selected + "/fills", query: expect.objectContaining({
      minAdmissionSequence: sequence, afterResultSequence: sequence, afterEngineSequence: "9007199254740995",
    }) }),
  ]));

  const olderOrder = page.getByRole("button", { name: "주문 상세 " + olderOrderId });
  await olderOrder.click();
  await expect(olderOrder.getByText("미체결", { exact: true })).toBeVisible();
  const detail = page.getByRole("region", { name: "주문 상세" });
  await detail.getByRole("button", { name: "잔량 취소", exact: true }).click();
  await expect(detail.getByText("예약금 반환 완료", { exact: true })).toBeVisible();
  await expect(olderOrder.getByText("취소", { exact: true })).toBeVisible();
  await expect.poll(async () => (await control(request)).retiredThrough).toBe(1);
});

test("updates a loaded older order after a fill while its detail stays closed", async ({ page, request }) => {
  await control(request, { op: "reset", scenario: "history" });
  await page.goto(app);
  const loadMore = page.getByRole("button", { name: "주문 더 보기" });
  const olderOrder = page.getByRole("button", { name: "주문 상세 " + olderOrderId });
  await expect(loadMore).toBeEnabled();
  await expect(olderOrder).toHaveCount(0);
  await loadMore.click();
  await expect(olderOrder.getByText("미체결", { exact: true })).toBeVisible();
  await expect(olderOrder).toHaveAttribute("aria-pressed", "false");

  await control(request, { op: "fillOlderOrder" });
  await expect(olderOrder.getByText("전량 체결", { exact: true })).toBeVisible();
  await expect(page.getByRole("region", { name: "주문 상세" })).toHaveCount(0);
});

test("trading stays reachable without horizontal overflow on mobile and desktop", async ({ page, request }) => {
  await control(request, { op: "reset" });
  await page.setViewportSize({ width: 320, height: 720 });
  await page.goto(app);
  const orderTab = page.getByRole("button", { name: "주문", exact: true });
  await orderTab.click();
  await expect(orderTab).toHaveAttribute("aria-pressed", "true");
  await expect(orderEntry(page)).toBeVisible();
  for (const width of [320, 390]) {
    await page.setViewportSize({ width, height: 800 });
    await expect(page.getByRole("heading", { name: "내 주문" })).toBeVisible();
    await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  }
  await page.setViewportSize({ width: 1024, height: 768 });
  await page.reload();
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await expect(page.getByRole("button", { name: "매수 주문", exact: true })).toBeInViewport({ ratio: 1 });
});
