import { LosslessNumber, parse } from "lossless-json";

const api = "/api/trading/v3";
const baselineMarketId = "BTC-USDT";
const userId = "browser-buyer";
const channel = api + "/channels/0";
const marketOrdersPath = /^\/api\/trading\/v3\/markets\/([^/]+)\/orders(?:\/|$)/;
const listPath = api + "/orders";
const balancesPath = api + "/users/" + userId + "/balances/";
const raw = (value) => new LosslessNumber(String(value));
const orderId = (value) => "O2" + String(value).padStart(32, "0");
const highSequence = "9007199254740993";
const olderHistorySequence = "4";
const zeroFee = { amount: "0", assetId: "BTC" };

function reset(options = {}) {
  return {
    scenario: options.scenario ?? "partial",
    balances: options.balances,
    rejectNextOrder: options.rejectNextOrder ?? false,
    configurationVersion: options.configurationVersion,
    loseOrder: options.loseOrder ?? false,
    loseCancel: options.loseCancel ?? false,
    holdReturn: options.holdReturn ?? false,
    catchingUp: options.catchingUp ?? false,
    calls: [],
    receipts: new Map(),
    orders: new Map(),
    issued: false,
    retiredThrough: 0,
    booked: 0,
    returned: 0,
  };
}

let state = reset();

async function readBody(request) {
  let body = "";
  for await (const chunk of request) body += chunk;
  return body;
}

function order(sequence, input, adjustments = {}, marketId = baselineMarketId) {
  return {
    orderId: orderId(sequence),
    userId,
    marketId,
    side: input.side,
    orderType: input.orderType,
    timeInForce: input.timeInForce,
    price: input.price ?? null,
    initialQuantity: input.quantity ?? null,
    quoteBudget: input.quoteBudget ?? null,
    expiresAt: input.expiresAt ?? null,
    admissionSequence: raw(sequence),
    state: "RESTING",
    financialStatus: "APPLIED",
    filledQuantity: raw(0),
    remainingQuantity: input.quantity ?? null,
    cancelledQuantity: raw(0),
    notExecutedQuantity: raw(0),
    ...adjustments,
  };
}

function historyOrder(sequence) {
  return state.orders.get(orderId(sequence)) ?? order(sequence, {
    side: "BUY", orderType: "LIMIT", timeInForce: "GTC", price: raw(100000000), quantity: raw(200000000),
  }, sequence === olderHistorySequence ? {} : { state: "FILLED", filledQuantity: raw(200000000), remainingQuantity: raw(0) });
}

function orderList(url) {
  const before = url.searchParams.get("beforeAdmissionSequence");
  if (state.scenario === "history") {
    return before
      ? { orders: [historyOrder(olderHistorySequence)], nextBeforeAdmissionSequence: null }
      : { orders: [historyOrder(highSequence)], nextBeforeAdmissionSequence: raw(highSequence) };
  }
  return { orders: [...state.orders.values()].reverse(), nextBeforeAdmissionSequence: null };
}

function fills(url, orderRecord) {
  const nextPage = url.searchParams.has("afterResultSequence");
  const fill = (sequence, settlementStatus) => ({
    tradeId: "TRADE-" + sequence,
    price: raw(100000000),
    quantity: raw(100000000),
    role: "TAKER",
    settlementStatus,
    chargedFee: settlementStatus === "COMPLETED" ? zeroFee : null,
  });
  const history = state.scenario === "history";
  return {
    code: "ORDER_FOUND",
    orderId: orderRecord.orderId,
    marketId: orderRecord.marketId,
    fills: history ? [nextPage ? fill("2", "PENDING") : fill("1", "COMPLETED")]
      : state.scenario === "partial" ? [fill("1", "COMPLETED")] : [],
    nextCursor: history && !nextPage ? { resultSequence: raw(highSequence), engineSequence: raw("9007199254740995") } : null,
    coveredAdmissionSequence: orderRecord.admissionSequence,
    settledFeeTotal: history || state.scenario === "partial" ? zeroFee : null,
  };
}

function finishReturn(id = orderId(1)) {
  const target = state.orders.get(id);
  state.orders.set(target.orderId, {
    ...target, financialStatus: "APPLIED", pendingReason: null,
    releasedAmount: target.orderType === "MARKET" && target.side === "SELL" ? target.cancelledQuantity : undefined,
  });
  state.returned++;
}

function fillOlderOrder() {
  const target = historyOrder(olderHistorySequence);
  state.orders.set(target.orderId, {
    ...target, state: "FILLED", filledQuantity: target.initialQuantity, remainingQuantity: raw(0),
  });
}

function acceptCommand(path, body, marketId) {
  const sequence = body.sequence.toString();
  const cancel = path.endsWith("/cancel");
  let outcome = { status: "ACCEPTED", userId, channel: 0, epoch: raw(1), sequence: body.sequence, marketId };
  if (cancel) {
    const id = path.split("/").at(-2);
    const target = state.orders.get(id) ?? (state.scenario === "history" && id === orderId(olderHistorySequence)
      ? historyOrder(olderHistorySequence) : undefined);
    if (target?.marketId !== marketId) throw new Error("cancel sent to a different market");
    state.orders.set(target.orderId, {
      ...target, state: "CANCELLED", financialStatus: "PENDING", pendingReason: "SETTLEMENT",
      remainingQuantity: raw(0), cancelledQuantity: raw(200000000),
    });
    if (!state.holdReturn) finishReturn(id);
    outcome = { ...outcome, orderId: target.orderId, cancelId: "cancel-" + sequence };
  } else if (state.scenario === "amount-rejected") {
    return { ...outcome, status: "REJECTED", reason: "ORDER_AMOUNT_OUT_OF_RANGE" };
  } else {
    let changes = state.scenario === "partial"
      ? { state: "PARTIALLY_FILLED", filledQuantity: raw(100000000), remainingQuantity: raw(200000000) }
      : { state: "MATCHING_PENDING", financialStatus: "PENDING" };
    if (state.scenario === "sell-out-of-range") {
      changes = {
        state: "TERMINATED", financialStatus: "PENDING", referencePrice: raw("10000000000000000"),
        remainingQuantity: raw(0), cancelledQuantity: body.quantity, executedQuoteAmount: raw(0),
        terminationReason: "ORDER_AMOUNT_OUT_OF_RANGE",
      };
    }
    const submittedOrder = order(sequence, body, changes, marketId);
    state.orders.set(submittedOrder.orderId, submittedOrder);
    state.booked++;
    outcome = { ...outcome, orderId: submittedOrder.orderId, admissionSequence: submittedOrder.admissionSequence };
  }
  return outcome;
}

function balance(assetId) {
  const baseAsset = assetId === "BTC";
  const balanceAfterOrder = state.booked > 0 && state.scenario === "partial";
  const available = baseAsset
    ? (balanceAfterOrder ? 100000000 : 0)
    : (state.returned > 0 ? 900000000 : balanceAfterOrder ? 700000000 : 1000000000);
  const reserved = !baseAsset && balanceAfterOrder && state.returned === 0 ? 200000000 : 0;
  return {
    code: "BALANCE_FOUND", userId, assetId, available: raw(state.balances?.[assetId] ?? available), reserved: raw(reserved),
    asOfLedgerSequence: raw(1 + state.booked + state.returned),
  };
}

export async function handleTradingFixture(request, response, url, json) {
  const path = url.pathname;
  if (path === "/__trade-fixture") {
    if (request.method === "POST") {
      const command = JSON.parse(await readBody(request));
      if (command.op === "reset") state = reset(command);
      if (command.op === "finishReturn") finishReturn();
      if (command.op === "fillOlderOrder") fillOlderOrder();
      if (command.op === "catchingUp") state.catchingUp = command.enabled;
      if (command.op === "rejectNextOrder") state.rejectNextOrder = true;
      if (command.op === "configurationVersion") state.configurationVersion = command.value;
    }
    json(response, {
      calls: state.calls, booked: state.booked, returned: state.returned, retiredThrough: state.retiredThrough,
    });
    return true;
  }

  const marketId = marketOrdersPath.exec(path)?.[1];
  const submittingOrder = marketId && path === api + "/markets/" + marketId + "/orders";
  if (path !== channel + "/epoch" && path !== channel + "/ack" && path !== listPath &&
      !marketId && !path.startsWith(balancesPath)) return false;

  if (request.method === "POST") {
    const payload = await readBody(request);
    const body = parse(payload);
    state.calls.push({ path, payload });
    if (body.userId !== userId) {
      json(response, { status: "INVALID_REQUEST" }, 400);
    } else if (path.endsWith("/epoch")) {
      const status = state.issued ? "ALREADY_ISSUED" : "ISSUED";
      if (body.expectedEpoch?.toString() !== "0") {
        json(response, { status: "EPOCH_MISMATCH" }, 409);
      } else {
        state.issued = true;
        json(response, { status, userId, channel: 0, epoch: raw(1), retiredThrough: raw(state.retiredThrough) });
      }
    } else if (path.endsWith("/ack")) {
      const through = Number(body.through.toString());
      const confirmed = [...state.receipts].filter(([sequence]) => Number(sequence) <= through);
      if (confirmed.length !== through || !confirmed.every(([, receipt]) => receipt.delivered)) {
        json(response, { status: "ACKNOWLEDGEMENT_REJECTED" }, 409);
      } else {
        state.retiredThrough = Math.max(state.retiredThrough, through);
        json(response, { status: "ACKNOWLEDGED", userId, channel: 0, epoch: raw(1), retiredThrough: raw(state.retiredThrough) });
      }
    } else {
      const key = body.sequence.toString();
      const previous = state.receipts.get(key);
      if (submittingOrder && state.rejectNextOrder) {
        state.rejectNextOrder = false;
        json(response, {
          status: "NOT_SUBMITTED", reason: "INVALID_REQUEST", userId, channel: 0, epoch: raw(1),
          sequence: body.sequence, marketId,
        }, 400);
      } else if (previous) {
        if (previous.path !== path || previous.payload !== payload) {
          json(response, { status: "PAYLOAD_CONFLICT" }, 409);
        } else {
          previous.delivered = true;
          json(response, previous.outcome, previous.outcome.status === "REJECTED" ? 422 : 202);
        }
      } else if (state.configurationVersion && body.expectedConfigurationVersion.toString() !== state.configurationVersion) {
        json(response, {
          status: "EXECUTION_CONTEXT_MISMATCH", userId, channel: 0, epoch: raw(1), sequence: body.sequence, marketId,
        }, 409);
      } else if (!state.issued || body.epoch?.toString() !== "1" || body.channel?.toString() !== "0" ||
          key !== String(state.receipts.size + 1)) {
        json(response, { status: "INVALID_REQUEST" }, 400);
      } else {
        const lose = submittingOrder ? state.loseOrder : state.loseCancel;
        const outcome = acceptCommand(path, body, marketId);
        state.receipts.set(key, { path, payload, outcome, delivered: !lose });
        if (lose && submittingOrder) {
          json(response, { ...outcome, status: "OUTCOME_UNKNOWN", orderId: null, admissionSequence: null }, 504);
        } else if (lose) {
          response.destroy();
        } else {
          json(response, outcome, outcome.status === "REJECTED" ? 422 : 202);
        }
      }
    }
    return true;
  }

  state.calls.push({ path, query: Object.fromEntries(url.searchParams) });
  if (path === listPath) {
    json(response, {
      code: "ORDER_LIST_FOUND", coveredAdmissionSequence: raw(highSequence), freshness: "CAUGHT_UP", ...orderList(url),
    });
  } else if (path.startsWith(balancesPath)) {
    if (state.catchingUp) {
      json(response, { code: "QUERY_CATCHING_UP", projectedThroughLedgerSequence: raw(1), observedLedgerSequence: raw(2) }, 202);
    } else {
      json(response, balance(path.split("/").at(-1)));
    }
  } else {
    const id = path.endsWith("/fills") ? path.split("/").at(-2) : path.split("/").at(-1);
    const record = state.orders.get(id) ??
      (state.scenario === "history" ? historyOrder(id.slice(2).replace(/^0+/, "")) : undefined);
    if (!record || record.marketId !== marketId) {
      json(response, { code: "ORDER_NOT_FOUND_AS_OF", coveredAdmissionSequence: raw(highSequence) }, 404);
    } else if (path.endsWith("/fills")) {
      json(response, fills(url, record));
    } else {
      json(response, { code: "ORDER_FOUND", coveredAdmissionSequence: record.admissionSequence, ...record });
    }
  }
  return true;
}
