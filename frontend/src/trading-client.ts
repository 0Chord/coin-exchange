import { isLosslessNumber, LosslessNumber, parse, stringify } from "lossless-json";
import { marketPath, maxLong } from "./market-catalog";

const api = "/api/trading/v3";
const legacyMarketId = "BTC-USDT";
const channel = 0;
const channelPath = "/channels/" + channel;

type JsonObject = Record<string, unknown>;
type OptionalOrderAmount =
  "price" | "initialQuantity" | "remainingQuantity" | "notExecutedQuantity" | "quoteBudget" |
  "executedQuoteAmount" | "unusedQuoteBudget" | "releasedAmount" | "referencePrice";

export type OrderTerms = {
  userId: string;
  marketId: string;
  tierId: string;
  configurationVersion: string;
  policyVersion: string;
  marketRevision: string;
  memberRevision: string;
  scheduleVersion: string;
  makerFeePpm: string;
  takerFeePpm: string;
  logPosition: string;
};

export type OrderInput = {
  side: "BUY" | "SELL";
  orderType: "LIMIT" | "MARKET";
  timeInForce: "GTC" | "IOC" | "FOK" | "GTD";
  price?: string;
  quantity?: string;
  quoteBudget?: string;
  expiresAt?: string;
};

export type TradeOrder = Pick<OrderInput, "side" | "orderType" | "timeInForce"> &
  Partial<Record<OptionalOrderAmount, string>> & {
    orderId: string;
    marketId: string;
    state: string;
    financialStatus: string;
    filledQuantity: string;
    cancelledQuantity: string;
    admissionSequence: string;
    expiresAt?: string;
    terminationReason?: string;
  };

export type TradeBalance = { available: string; reserved: string; asOfLedgerSequence: string };
export type TradeFee = { amount: string; assetId: string };
export type TradeFill = {
  tradeId: string;
  price: string;
  quantity: string;
  settlementStatus: string;
  chargedFee?: TradeFee;
};
export type FillCursor = { resultSequence: string; engineSequence: string };
export type TradeReading<T> = { status: "ready" | "waiting" | "unavailable" | "missing"; data?: T; lagging?: boolean; authRequired?: boolean };

export type OrderReference = { marketId: string; orderId: string };

export type TradeCommandResult = {
  status: "accepted" | "pending" | "rejected" | "blocked";
  code: string;
  orderId?: string;
  admissionSequence?: string;
  marketId?: string;
};

type PendingCommand = { authenticated?: boolean; kind: "order" | "cancel"; marketId: string; orderId?: string; sequence: string; body: string };
type OrderReceipt = OrderReference & { admissionSequence?: string; cancelId?: string };
type Session = {
  epoch: string;
  nextSequence: string;
  acknowledgement?: string;
  pending?: PendingCommand;
  lastOrder?: OrderReceipt;
};

function object(value: unknown): JsonObject {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw new TypeError("객체 응답이 필요합니다.");
  return value as JsonObject;
}

function string(value: unknown): string {
  if (typeof value !== "string" || !value) throw new TypeError("문자열 응답이 필요합니다.");
  return value;
}

function integer(value: unknown): string {
  const text = isLosslessNumber(value) ? value.toString() : string(value);
  if (!/^(0|[1-9]\d*)$/.test(text)) throw new TypeError("정수 응답이 필요합니다.");
  return text;
}

function optional<T>(value: unknown, read: (raw: unknown) => T): T | undefined {
  return value == null ? undefined : read(value);
}

function list<T>(value: unknown, read: (raw: unknown) => T): T[] {
  if (!Array.isArray(value)) throw new TypeError("배열 응답이 필요합니다.");
  return value.map(read);
}

function oneOf<T extends string>(value: unknown, choices: readonly T[]): T {
  const choice = choices.find((choice) => choice === value);
  if (!choice) throw new TypeError("지원하는 주문 조건이 필요합니다.");
  return choice;
}

function readOrder(value: unknown): TradeOrder {
  const raw = object(value);
  return {
    orderId: string(raw.orderId),
    marketId: string(raw.marketId),
    side: oneOf(raw.side, ["BUY", "SELL"]),
    orderType: oneOf(raw.orderType, ["LIMIT", "MARKET"]),
    timeInForce: oneOf(raw.timeInForce, ["GTC", "IOC", "FOK", "GTD"]),
    state: string(raw.state),
    financialStatus: string(raw.financialStatus),
    admissionSequence: integer(raw.admissionSequence),
    filledQuantity: integer(raw.filledQuantity),
    cancelledQuantity: integer(raw.cancelledQuantity),
    price: optional(raw.price, integer),
    initialQuantity: optional(raw.initialQuantity, integer),
    remainingQuantity: optional(raw.remainingQuantity, integer),
    notExecutedQuantity: optional(raw.notExecutedQuantity, integer),
    quoteBudget: optional(raw.quoteBudget, integer),
    executedQuoteAmount: optional(raw.executedQuoteAmount, integer),
    unusedQuoteBudget: optional(raw.unusedQuoteBudget, integer),
    releasedAmount: optional(raw.releasedAmount, integer),
    referencePrice: optional(raw.referencePrice, integer),
    terminationReason: optional(raw.terminationReason, string),
    expiresAt: optional(raw.expiresAt, string),
  };
}

function readFee(value: unknown): TradeFee {
  const raw = object(value);
  return { amount: integer(raw.amount), assetId: string(raw.assetId) };
}

function readFill(value: unknown): TradeFill {
  const raw = object(value);
  return {
    tradeId: string(raw.tradeId),
    price: integer(raw.price),
    quantity: integer(raw.quantity),
    settlementStatus: string(raw.settlementStatus),
    chargedFee: optional(raw.chargedFee, readFee),
  };
}

function readCursor(value: unknown): FillCursor {
  const raw = object(value);
  return { resultSequence: integer(raw.resultSequence), engineSequence: integer(raw.engineSequence) };
}

export function parseTradingAmount(value: string, decimals: number): string | undefined {
  if (!Number.isInteger(decimals) || decimals < 0 || decimals > 18) return;
  const text = value.trim();
  if (!/^\d+(?:\.\d+)?$/.test(text)) return;
  const [whole, fraction = ""] = text.split(".");
  if (fraction.length > decimals) return;
  const digits = (whole + fraction.padEnd(decimals, "0")).replace(/^0+/, "");
  if (!digits || digits.length > 19 || BigInt(digits) > maxLong) return;
  return digits;
}

function commandAmount(value: string): LosslessNumber {
  if (!/^[1-9]\d{0,18}$/.test(value) || BigInt(value) > maxLong) {
    throw new TypeError("주문 금액이 정수 범위를 벗어났습니다.");
  }
  return new LosslessNumber(value);
}

function authHeaders(token?: string): Record<string, string> {
  return token ? { Authorization: "Bearer " + token } : {};
}

function termInteger(value: unknown, min = 1n, max = maxLong) {
  const text = integer(string(value));
  if (text.length > 19 || BigInt(text) < min || BigInt(text) > max) throw new TypeError("주문 조건 값이 범위를 벗어났습니다.");
  return text;
}

async function read<T>(
  token: string | undefined,
  path: string,
  code: string,
  decode: (raw: JsonObject) => T,
  signal?: AbortSignal,
): Promise<TradeReading<T>> {
  try {
    const deadline = AbortSignal.timeout(4_000);
    const response = await fetch(api + path, {
      headers: authHeaders(token),
      cache: "no-store",
      signal: signal ? AbortSignal.any([signal, deadline]) : deadline,
    });
    if (response.status === 401 || response.status === 403) return { status: "unavailable", authRequired: true };
    const raw = object(parse(await response.text()));
    if (response.status === 404 && (raw.code === "ORDER_NOT_FOUND_AS_OF" || raw.code === "BALANCE_NOT_FOUND")) {
      return { status: "missing" };
    }
    if (response.status === 202 && raw.code === "QUERY_CATCHING_UP") return { status: "waiting" };
    if (response.status === 503 && raw.code === "QUERY_NOT_READY") return { status: "waiting" };
    if (response.status === 200 && raw.code === code) {
      return { status: "ready", data: decode(raw), lagging: raw.freshness === "LAGGING" };
    }
  } catch {
    return { status: "unavailable" };
  }
  return { status: "unavailable" };
}

function query(path: string, parameters: Record<string, string | undefined>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(parameters)) {
    if (value !== undefined) search.set(key, value);
  }
  return search.size ? path + "?" + search.toString() : path;
}

function jsonRequest(value: JsonObject): string {
  const body = stringify(value);
  if (body === undefined) throw new TypeError("요청을 만들 수 없습니다.");
  return body;
}

async function post(token: string | undefined, path: string, body: string) {
  const response = await fetch(api + path, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...(token ? { Accept: "application/vnd.exchange.trading-policy.v1+json, application/json;q=0.9" } : {}),
      ...authHeaders(token),
    },
    body,
    signal: AbortSignal.timeout(12_000),
  });
  return { status: response.status, raw: object(parse(await response.text())) };
}

function orderFields(input: OrderInput): JsonObject {
  const { side, orderType, timeInForce, price, quantity, quoteBudget, expiresAt } = input;
  const fields: JsonObject = { side, orderType, timeInForce };
  if (orderType === "LIMIT" && price && quantity && !quoteBudget) {
    fields.price = commandAmount(price);
    fields.quantity = commandAmount(quantity);
    if (timeInForce === "GTD") {
      fields.expiresAt = new Date(string(expiresAt)).toISOString();
    } else if (expiresAt) {
      throw new TypeError("만료 시각은 GTD에서만 입력합니다.");
    }
  } else if (orderType === "MARKET" && timeInForce === "IOC" && !price && !expiresAt) {
    if (side === "BUY" && quoteBudget && !quantity) fields.quoteBudget = commandAmount(quoteBudget);
    else if (side === "SELL" && quantity && !quoteBudget) fields.quantity = commandAmount(quantity);
    else throw new TypeError("시장가 매수 예산 또는 매도 수량이 필요합니다.");
  } else {
    throw new TypeError("주문 유형에 맞는 가격과 수량이 필요합니다.");
  }
  return fields;
}

function blocked(code: string): TradeCommandResult {
  return { status: "blocked", code };
}

function pendingResult(code: string, { marketId, orderId }: PendingCommand): TradeCommandResult {
  return { status: "pending", code, marketId, orderId };
}

function marketOrders(marketId: string) {
  return marketPath(marketId) + "/orders";
}

function orderPath({ marketId, orderId }: OrderReference) {
  return marketOrders(marketId) + "/" + encodeURIComponent(orderId);
}

export function createTradingClient(userId: string, token?: string) {
  const key = "upether:trading:v2:" + userId + ":" + channel;
  const legacyKey = "upether:trading:v1:" + legacyMarketId + ":" + userId;
  const user = encodeURIComponent(userId);

  function readSession(saved: string | null, legacy = false): Session | undefined {
    if (saved === null) return;
    const raw = object(JSON.parse(saved));
    const epoch = integer(raw.epoch);
    const nextSequence = integer(raw.nextSequence);
    const acknowledgement = optional(raw.acknowledgement, integer);
    if (BigInt(epoch) < 1n || BigInt(epoch) > maxLong ||
        BigInt(nextSequence) < 1n || BigInt(nextSequence) > maxLong + 1n ||
        (acknowledgement !== undefined && (acknowledgement === "0" || BigInt(acknowledgement) >= BigInt(nextSequence)))) {
      throw new TypeError("주문 세션을 확인할 수 없습니다.");
    }
    const pending = optional(raw.pending, (value): PendingCommand => {
      const command = object(value);
      const kind = oneOf(command.kind, ["order", "cancel"] as const);
      const marketId = legacy ? legacyMarketId : string(command.marketId);
      const orderId = optional(command.orderId, string);
      const sequence = integer(command.sequence);
      const body = string(command.body);
      const fields = object(parse(body));
      commandAmount(integer(fields.expectedConfigurationVersion));
      if (fields.expectedMarketRevision !== undefined || fields.expectedMemberRevision !== undefined) {
        if (kind !== "order") throw new TypeError("취소 요청에 주문 조건이 포함됐습니다.");
        termInteger(fields.expectedMarketRevision);
        termInteger(fields.expectedMemberRevision, 0n);
      }
      if (sequence !== nextSequence || (kind === "cancel") !== Boolean(orderId) ||
          fields.userId !== userId || integer(fields.channel) !== String(channel) ||
          integer(fields.epoch) !== epoch || integer(fields.sequence) !== sequence) {
        throw new TypeError("저장한 요청을 확인할 수 없습니다.");
      }
      const authenticated = command.authenticated === true || fields.expectedMemberRevision !== undefined;
      return { kind, marketId, orderId, sequence, body, authenticated: authenticated || undefined };
    });
    const lastOrder = optional(raw.lastOrder, (value): OrderReceipt => {
      const receipt = object(value);
      return {
        marketId: legacy ? legacyMarketId : string(receipt.marketId),
        orderId: string(receipt.orderId),
        admissionSequence: optional(receipt.admissionSequence, integer),
        cancelId: optional(receipt.cancelId, string),
      };
    });
    return { epoch, nextSequence, acknowledgement, pending, lastOrder };
  }

  function save(session: Session) {
    localStorage.setItem(key, JSON.stringify(session));
  }

  function visibleSession(): Session | undefined {
    try {
      return readSession(localStorage.getItem(key)) ?? readSession(localStorage.getItem(legacyKey), true);
    } catch {
      return undefined;
    }
  }

  async function withSession(
    action: (session?: Session) => Promise<TradeCommandResult>,
  ): Promise<TradeCommandResult> {
    try {
      if (!navigator.locks) return blocked("SESSION_UNAVAILABLE");
      return await navigator.locks.request(key, { ifAvailable: true }, (lock) => {
        if (!lock) return blocked("COMMAND_IN_PROGRESS");
        const session = readSession(localStorage.getItem(key));
        if (session || localStorage.getItem(legacyKey) === null) return action(session);
        return navigator.locks.request(legacyKey, { ifAvailable: true }, (legacyLock) => {
          if (!legacyLock) return blocked("COMMAND_IN_PROGRESS");
          const previous = readSession(localStorage.getItem(legacyKey), true);
          if (previous) {
            save(previous);
            localStorage.removeItem(legacyKey);
          }
          return action(previous);
        });
      });
    } catch {
      return blocked("SESSION_UNAVAILABLE");
    }
  }

  async function acknowledge(session: Session) {
    const through = session.acknowledgement;
    if (through === undefined) return;
    try {
      const { status, raw } = await post(token, channelPath + "/ack", jsonRequest({
        userId,
        epoch: commandAmount(session.epoch),
        through: commandAmount(through),
      }));
      if (status !== 200 || raw.status !== "ACKNOWLEDGED" || raw.userId !== userId ||
          integer(raw.channel) !== String(channel) || integer(raw.epoch) !== session.epoch ||
          BigInt(integer(raw.retiredThrough)) < BigInt(through)) return;
    } catch {
      return;
    }
    session.acknowledgement = undefined;
    save(session);
  }

  async function send(session: Session, command: PendingCommand, firstAttempt = false): Promise<TradeCommandResult> {
    const { marketId, orderId } = command;
    if (command.kind === "cancel" && !orderId) return blocked("INVALID_INPUT");
    const path = orderId ? orderPath({ marketId, orderId }) + "/cancel" : marketOrders(marketId);
    let result;
    try {
      result = await post(token, path, command.body);
    } catch {
      return pendingResult("OUTCOME_UNKNOWN", command);
    }
    const { status, raw } = result;
    const code = [raw.reason, raw.status, raw.code].find((value) => typeof value === "string" && value) as string | undefined;
    const reason = code ?? "OUTCOME_UNKNOWN";
    const firstContextMismatch = firstAttempt && status === 409 &&
      (reason === "EXECUTION_CONTEXT_MISMATCH" || reason === "POLICY_CHANGED");
    if (status === 409 && !firstContextMismatch) return blocked(reason);
    const preparing = firstAttempt && command.kind === "order" && status === 503 &&
      raw.status === "NOT_SUBMITTED" && raw.reason === "MARKET_PREPARING";
    const firstInvalidRequest = firstAttempt && status === 400 &&
      ((raw.status === "NOT_SUBMITTED" && raw.reason === "INVALID_REQUEST") || raw.status === "INVALID_IDENTIFIER");
    if (status === 400 && !firstInvalidRequest) return blocked(reason);
    const accepted = status === 202 && raw.status === "ACCEPTED";
    const rejected = status === 422 && raw.status === "REJECTED";
    const confirmedUnused = preparing || firstInvalidRequest || firstContextMismatch;
    if (!accepted && !rejected && !confirmedUnused) return pendingResult(reason, command);

    let receipt: OrderReceipt | undefined;
    try {
      if (raw.userId !== userId || integer(raw.channel) !== String(channel) ||
          integer(raw.epoch) !== session.epoch || integer(raw.sequence) !== command.sequence ||
          raw.marketId !== marketId) {
        return pendingResult("OUTCOME_UNKNOWN", command);
      }
      if (confirmedUnused) {
        // The first attempt never entered admission, so this sequence can be used again.
        save(session);
        return blocked(reason);
      }
      if (accepted && command.kind === "order") {
        receipt = { marketId, orderId: string(raw.orderId), admissionSequence: integer(raw.admissionSequence) };
      } else if (accepted && orderId && orderId === raw.orderId) {
        receipt = {
          marketId,
          orderId,
          admissionSequence: session.lastOrder?.orderId === orderId ? session.lastOrder.admissionSequence : undefined,
          cancelId: string(raw.cancelId),
        };
      } else if (accepted) {
        return pendingResult("OUTCOME_UNKNOWN", command);
      }
    } catch {
      return pendingResult("OUTCOME_UNKNOWN", command);
    }

    const updated: Session = {
      epoch: session.epoch,
      nextSequence: (BigInt(command.sequence) + 1n).toString(),
      acknowledgement: command.sequence,
      lastOrder: receipt ?? session.lastOrder,
    };
    save(updated);
    await acknowledge(updated);
    return {
      status: accepted ? "accepted" : "rejected",
      code: reason,
      orderId: receipt?.orderId ?? command.orderId,
      marketId,
      admissionSequence: receipt?.admissionSequence,
    };
  }

  async function begin(): Promise<Session | TradeCommandResult> {
    try {
      const { status, raw } = await post(token, channelPath + "/epoch", jsonRequest({ userId, expectedEpoch: 0 }));
      if (status === 200 && raw.status === "ISSUED" && raw.userId === userId &&
          integer(raw.channel) === String(channel) && integer(raw.epoch) === "1") {
        const issued = { epoch: "1", nextSequence: "1" };
        save(issued);
        return issued;
      }
      // 이미 존재하는 채널의 다음 순번은 발급 응답만으로 알 수 없다.
      return blocked(raw.status === "ALREADY_ISSUED" ? "MISSING_SESSION" : optional(raw.reason, string) ??
        optional(raw.status, string) ?? "SESSION_UNAVAILABLE");
    } catch {
      return blocked("SESSION_UNAVAILABLE");
    }
  }

  function command(
    kind: PendingCommand["kind"],
    marketId: string,
    configurationVersion: string,
    fields: JsonObject,
    orderId?: string,
  ): Promise<TradeCommandResult> {
    return withSession(async (existing) => {
      const session = existing ?? await begin();
      if ("status" in session) return session;
      if (session.pending) return pendingResult("PENDING_COMMAND", session.pending);
      if (BigInt(session.nextSequence) > maxLong) return blocked("SEQUENCE_EXHAUSTED");
      await acknowledge(session);

      const pending: PendingCommand = {
        authenticated: token ? true : undefined,
        kind,
        marketId,
        orderId,
        sequence: session.nextSequence,
        body: jsonRequest({
          userId,
          channel,
          epoch: commandAmount(session.epoch),
          sequence: commandAmount(session.nextSequence),
          expectedConfigurationVersion: commandAmount(configurationVersion),
          ...fields,
        }),
      };
      save({ ...session, pending });
      return send(session, pending, true);
    });
  }

  return {
    pending(): Pick<PendingCommand, "kind" | "marketId" | "orderId" | "authenticated"> | undefined {
      const pending = visibleSession()?.pending;
      if (pending) return { kind: pending.kind, marketId: pending.marketId, orderId: pending.orderId, authenticated: pending.authenticated };
    },
    lastOrder(): OrderReceipt | undefined {
      return visibleSession()?.lastOrder;
    },
    async terms(marketId: string, signal?: AbortSignal): Promise<OrderTerms | undefined> {
      if (!token) return;
      const deadline = AbortSignal.timeout(4_000);
      try {
        const response = await fetch(api + "/me" + marketPath(marketId) + "/terms", {
          headers: authHeaders(token),
          cache: "no-store",
          signal: signal ? AbortSignal.any([signal, deadline]) : deadline,
        });
        if (response.status !== 200) return;
        const value = object(await response.json());
        if (value.marketId !== marketId || value.userId !== userId) return;
        return {
          userId, marketId, tierId: string(value.tierId),
          configurationVersion: termInteger(value.configurationVersion),
          policyVersion: termInteger(value.policyVersion),
          marketRevision: termInteger(value.marketRevision),
          memberRevision: termInteger(value.memberRevision, 0n),
          scheduleVersion: termInteger(value.scheduleVersion),
          makerFeePpm: termInteger(value.makerFeePpm, 0n, 1_000_000n),
          takerFeePpm: termInteger(value.takerFeePpm, 0n, 1_000_000n),
          logPosition: termInteger(value.logPosition, 0n),
        };
      } catch {
        return;
      }
    },
    submit(marketId: string, configurationVersion: string, input: OrderInput, terms?: OrderTerms): Promise<TradeCommandResult> {
      try {
        const fields = orderFields(input);
        if (terms) {
          if (!token || userId !== terms.userId || terms.marketId !== marketId || terms.configurationVersion !== configurationVersion) {
            return Promise.resolve(blocked("POLICY_CHANGED"));
          }
          fields.expectedMarketRevision = termInteger(terms.marketRevision);
          fields.expectedMemberRevision = termInteger(terms.memberRevision, 0n);
        }
        return command("order", marketId, configurationVersion, fields);
      } catch {
        return Promise.resolve(blocked("INVALID_INPUT"));
      }
    },
    cancel(target: OrderReference, configurationVersion: string): Promise<TradeCommandResult> {
      if (!target.orderId) return Promise.resolve(blocked("INVALID_INPUT"));
      return command("cancel", target.marketId, configurationVersion, {}, target.orderId);
    },
    retry(): Promise<TradeCommandResult> {
      return withSession(async (session) => {
        if (!session?.pending) return blocked("NO_PENDING_COMMAND");
        if (session.pending.authenticated && !token) return blocked("AUTH_REQUIRED");
        await acknowledge(session);
        return send(session, session.pending);
      });
    },
    orders(before?: string, signal?: AbortSignal) {
      return read(token, query("/orders", { userId, limit: "20", beforeAdmissionSequence: before }), "ORDER_LIST_FOUND", (raw) => ({
        orders: list(raw.orders, readOrder),
        nextCursor: optional(raw.nextBeforeAdmissionSequence, integer),
      }), signal);
    },
    order(target: OrderReference, minAdmissionSequence?: string, signal?: AbortSignal) {
      return read(token, query(orderPath(target), { minAdmissionSequence }), "ORDER_FOUND", readOrder, signal);
    },
    fills(target: OrderReference, after?: FillCursor, signal?: AbortSignal, minAdmissionSequence?: string) {
      const path = orderPath(target) + "/fills";
      return read(token, query(path, {
        limit: "20",
        minAdmissionSequence,
        afterResultSequence: after?.resultSequence,
        afterEngineSequence: after?.engineSequence,
      }), "ORDER_FOUND", (raw) => ({
        fills: list(raw.fills, readFill),
        nextCursor: optional(raw.nextCursor, readCursor),
        settledFeeTotal: optional(raw.settledFeeTotal, readFee),
      }), signal);
    },
    balance(assetId: string, signal?: AbortSignal) {
      return read(token, "/users/" + user + "/balances/" + encodeURIComponent(assetId), "BALANCE_FOUND", (raw): TradeBalance => ({
        available: integer(raw.available),
        reserved: integer(raw.reserved),
        asOfLedgerSequence: integer(raw.asOfLedgerSequence),
      }), signal);
    },
  };
}

export type TradingClient = ReturnType<typeof createTradingClient>;
