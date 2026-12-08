import { isLosslessNumber, parse } from "lossless-json";
import type { Interval } from "./format";

const marketId = "BTC-USDT";
const api = "/api/trading/v3";
const market = api + "/markets/" + marketId;
const topics = ["orderBook", "candles"] as const;
const heartbeatTimeout = 30_000;
const tradeRefreshInterval = 1_000;
const tradeMaxRetryInterval = 8_000;
const latestTradeReadTimeout = 3_000;

type Topic = (typeof topics)[number];
type RecordValue = Record<string, unknown>;
type SourceStatus = "notReady" | "unavailable" | "inconsistent";
type ViewStatus = SourceStatus | "ready" | "lagging" | "reconnecting";

export type Reading<T> = { status: ViewStatus; data?: T };
export type Level = { price: string; quantity: string };
export type OrderBook = { sequence: string; bids: Level[]; asks: Level[] };
export type Candle = {
  startedAt: number;
  open: string;
  high: string;
  low: string;
  close: string;
  volume: string;
};
export type CandleSeries = {
  sequence: string;
  sourceSequence: string;
  from?: number;
  to?: number;
  values: Candle[];
};
export type Trade = { price: string; settledAt: number };
export type MarketState = {
  interval: Interval;
  book: Reading<OrderBook>;
  candles: Reading<CandleSeries>;
  trade: Reading<Trade>;
};

type Subscription = { id: string; interval: Interval };
type Revision = { sequence: string; to?: number };
type TradeSnapshot = { through: bigint; trade?: Trade };

function object(value: unknown): RecordValue {
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new TypeError("시세 객체가 필요합니다.");
  }
  return value as RecordValue;
}

function integer(value: unknown) {
  const text = isLosslessNumber(value) ? value.toString() : value;
  if (typeof text !== "string" || !/^(0|[1-9]\d*)$/.test(text)) {
    throw new TypeError("시세 정수 형식이 잘못되었습니다.");
  }
  return text;
}

function instant(value: unknown) {
  const time = typeof value === "string" ? Date.parse(value) : NaN;
  if (!Number.isFinite(time)) throw new TypeError("UTC 시각이 필요합니다.");
  return time;
}

function asList(value: unknown, limit: number) {
  if (!Array.isArray(value) || value.length > limit) {
    throw new TypeError("시세 배열 범위를 벗어났습니다.");
  }
  return value as unknown[];
}

function level(raw: unknown): Level {
  const { price, quantity } = object(raw);
  return { price: integer(price), quantity: integer(quantity) };
}

function orderBook(raw: RecordValue): OrderBook {
  return {
    sequence: integer(raw.asOfMatchingResultSequence),
    bids: asList(raw.bids, 10).map(level),
    asks: asList(raw.asks, 10).map(level),
  };
}

function candle(raw: unknown): Candle {
  const { startedAt, open, high, low, close, volume } = object(raw);
  return {
    startedAt: instant(startedAt),
    open: integer(open),
    high: integer(high),
    low: integer(low),
    close: integer(close),
    volume: integer(volume),
  };
}

function candleSeries(raw: RecordValue, windowRequired = false): CandleSeries {
  const hasWindow = windowRequired || raw.from !== undefined || raw.to !== undefined;
  return {
    sequence: integer(raw.asOfSettlementResultSequence),
    sourceSequence: integer(raw.sourceSettlementResultSequence),
    from: hasWindow ? instant(raw.from) : undefined,
    to: hasWindow ? instant(raw.to) : undefined,
    values: asList(raw.candles, 60).map(candle),
  };
}

function trade(value: unknown): Trade {
  const { price, settledAt } = object(value);
  return { price: integer(price), settledAt: instant(settledAt) };
}

function latestTrade(raw: RecordValue): Reading<TradeSnapshot> {
  if (raw.code !== "LATEST_SETTLED_TRADE" && raw.code !== "NO_SETTLED_TRADE_AS_OF") {
    return { status: httpStatus(raw.code) };
  }
  return {
    status: "ready",
    data: {
      through: BigInt(integer(raw.asOfSettlementResultSequence)),
      trade: raw.code === "LATEST_SETTLED_TRADE" ? trade(raw.trade) : undefined,
    },
  };
}

function isSourceStatus(value: unknown): value is SourceStatus {
  return value === "notReady" || value === "unavailable" || value === "inconsistent";
}

function httpStatus(code: unknown): SourceStatus {
  switch (code) {
    case "QUERY_NOT_READY":
    case "QUERY_CATCHING_UP":
      return "notReady";
    case "QUERY_INCONSISTENT":
      return "inconsistent";
    default:
      return "unavailable";
  }
}

async function read<T>(
  path: string,
  signal: AbortSignal,
  parseReading: (raw: RecordValue) => Reading<T>,
): Promise<Reading<T>> {
  try {
    const response = await fetch(market + path, { signal, cache: "no-store" });
    if (!response.ok && response.status !== 503) return { status: "unavailable" };
    return parseReading(object(parse(await response.text())));
  } catch {
    return { status: "unavailable" };
  }
}

function regressed(next: Revision, previous?: Revision) {
  if (!previous) return false;
  const difference = BigInt(next.sequence) - BigInt(previous.sequence);
  return difference < 0n || (difference === 0n && next.to !== undefined &&
    previous.to !== undefined && next.to < previous.to);
}

export function connectMarketData(render: (state: MarketState) => void) {
  const state: MarketState = {
    interval: "1m",
    book: { status: "notReady" },
    candles: { status: "notReady" },
    trade: { status: "notReady" },
  };
  const lifetime = new AbortController();
  const streamTopics = new Set<Topic>();
  const candleRevisions = new Map<Interval, Revision>();
  let candleRequest: AbortController | undefined;
  let socket: WebSocket | undefined;
  let active: Subscription | undefined;
  let pending: Subscription | undefined;
  let subscriptionSequence = 0;
  let retryTimer: number | undefined;
  let watchdog: number | undefined;
  let retryDelay = 250;
  let tradeThrough = -1n;
  let wantedTradeThrough = -1n;
  let tradeReadInFlight = false;
  let tradeReadTimer: number | undefined;
  let nextTradeReadAt = 0;
  let tradeRetryDelay = tradeRefreshInterval;

  function scheduleTradeRead() {
    if (tradeReadInFlight || tradeReadTimer !== undefined || lifetime.signal.aborted) return;
    if (tradeThrough >= 0n && tradeThrough >= wantedTradeThrough) return;
    tradeReadTimer = window.setTimeout(() => {
      tradeReadTimer = undefined;
      tradeReadInFlight = true;
      nextTradeReadAt = performance.now() + tradeRefreshInterval;
      const signal = AbortSignal.any([lifetime.signal, AbortSignal.timeout(latestTradeReadTimeout)]);
      void read("/trades/latest", signal, latestTrade).then(({ data, status }) => {
        tradeReadInFlight = false;
        if (lifetime.signal.aborted) return;
        const previousThrough = tradeThrough;
        if (data && data.through >= tradeThrough) {
          tradeThrough = data.through;
          state.trade = { status, data: data.trade };
          render(state);
        } else if (!data && state.trade.status !== status) {
          state.trade = { ...state.trade, status };
          render(state);
        }
        if (tradeThrough > previousThrough) {
          tradeRetryDelay = tradeRefreshInterval;
        } else {
          nextTradeReadAt = performance.now() + tradeRetryDelay;
          tradeRetryDelay = Math.min(tradeRetryDelay * 2, tradeMaxRetryInterval);
        }
        scheduleTradeRead();
      });
    }, Math.max(0, Math.ceil(nextTradeReadAt - performance.now())));
  }

  function observeTradeSource(through: bigint) {
    if (through <= tradeThrough || through <= wantedTradeThrough) return;
    wantedTradeThrough = through;
    scheduleTradeRead();
  }

  function subscribe() {
    if (socket?.readyState !== WebSocket.OPEN) return;
    pending = { id: "s" + ++subscriptionSequence, interval: state.interval };
    socket.send(JSON.stringify({
      op: "replaceSubscription",
      subscriptionId: pending.id,
      marketId,
      topics,
      interval: pending.interval,
    }));
  }

  function handleMessage(raw: RecordValue) {
    if (raw.type === "heartbeat") return true;
    if (raw.type === "subscribed") {
      if (pending && raw.subscriptionId === pending.id) {
        active = pending;
        pending = undefined;
        retryDelay = 250;
      }
      return true;
    }
    if (raw.type === "error") {
      if (pending && raw.subscriptionId === pending.id) {
        pending = undefined;
        state.candles = { ...state.candles, status: "unavailable" };
        render(state);
      }
      return true;
    }
    if (pending || !active || raw.subscriptionId !== active.id) return false;
    const topic = raw.topic;
    if (topic !== "orderBook" && topic !== "candles") return false;
    if (topic === "candles" && active.interval !== state.interval) return false;

    if (raw.type === "status" && isSourceStatus(raw.state)) {
      if (topic === "orderBook") state.book = { ...state.book, status: raw.state };
      else state.candles = { ...state.candles, status: raw.state };
    } else if (raw.type === "snapshot" && (raw.state === "ready" || raw.state === "lagging")) {
      if (topic === "orderBook") {
        const data = orderBook(raw);
        if (regressed(data, state.book.data)) return false;
        state.book = { data, status: raw.state };
      } else {
        if (raw.interval !== state.interval) return false;
        const data = candleSeries(raw, true);
        if (regressed(data, candleRevisions.get(state.interval))) return false;
        state.candles = { data, status: raw.state };
        candleRevisions.set(state.interval, { sequence: data.sequence, to: data.to });
        observeTradeSource(BigInt(data.sourceSequence));
      }
    } else {
      return false;
    }
    streamTopics.add(topic);
    render(state);
    return true;
  }

  function disconnect(current: WebSocket) {
    if (socket !== current) return;
    socket = undefined;
    active = undefined;
    pending = undefined;
    window.clearTimeout(watchdog);
    current.close();
    if (lifetime.signal.aborted) return;
    state.book = { ...state.book, status: "reconnecting" };
    state.candles = { ...state.candles, status: "reconnecting" };
    render(state);
    retryTimer = window.setTimeout(open, retryDelay);
    retryDelay = Math.min(retryDelay * 2, 5_000);
  }

  function open() {
    const url = new URL(api + "/market-data/ws", window.location.href);
    url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
    const current = new WebSocket(url);
    socket = current;
    function watch() {
      window.clearTimeout(watchdog);
      watchdog = window.setTimeout(() => disconnect(current), heartbeatTimeout);
    }
    watch();
    current.addEventListener("open", () => {
      if (socket !== current) return;
      watch();
      subscribe();
    });
    current.addEventListener("message", ({ data }) => {
      if (socket !== current || typeof data !== "string") return;
      try {
        if (handleMessage(object(JSON.parse(data)))) watch();
      } catch (error) {
        if (!(error instanceof SyntaxError || error instanceof TypeError)) throw error;
      }
    });
    current.addEventListener("close", () => disconnect(current));
    current.addEventListener("error", () => disconnect(current));
  }

  function loadCandles(interval: Interval) {
    candleRequest?.abort();
    const request = new AbortController();
    candleRequest = request;
    void read<CandleSeries>("/candles?interval=" + interval + "&count=60", request.signal, (raw) => {
      if (raw.code !== "CANDLES_FOUND") return { status: httpStatus(raw.code) };
      if (raw.interval !== interval) return { status: "unavailable" };
      const data = candleSeries(raw);
      return {
        data,
        status: BigInt(data.sequence) < BigInt(data.sourceSequence) ? "lagging" : "ready",
      };
    }).then((reading) => {
      if (request.signal.aborted || streamTopics.has("candles")) return;
      if (reading.data) {
        const previous = candleRevisions.get(interval);
        if (regressed(reading.data, previous)) return;
        if (reading.data.to !== undefined || previous?.sequence !== reading.data.sequence) {
          candleRevisions.set(interval, { sequence: reading.data.sequence, to: reading.data.to });
        }
      }
      state.candles = reading;
      render(state);
    });
  }

  render(state);
  void read<OrderBook>("/order-book", lifetime.signal, (raw) =>
    raw.code === "ORDER_BOOK_FOUND"
      ? { data: orderBook(raw), status: "ready" }
      : { status: httpStatus(raw.code) },
  ).then((reading) => {
    if (lifetime.signal.aborted || streamTopics.has("orderBook")) return;
    state.book = reading;
    render(state);
  });
  scheduleTradeRead();
  loadCandles(state.interval);
  open();

  return {
    selectInterval(interval: Interval) {
      if (state.interval === interval) return;
      state.interval = interval;
      state.candles = { status: "notReady" };
      streamTopics.delete("candles");
      render(state);
      loadCandles(interval);
      subscribe();
    },
    close() {
      lifetime.abort();
      candleRequest?.abort();
      window.clearTimeout(retryTimer);
      window.clearTimeout(tradeReadTimer);
      if (socket) disconnect(socket);
    },
  };
}
