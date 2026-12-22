import { isLosslessNumber, parse } from "lossless-json";
import type { Interval } from "./format";
import { marketPath } from "./market-catalog";

const api = "/api/trading/v3";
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
  marketId: string;
  interval: Interval;
  book: Reading<OrderBook>;
  candles: Reading<CandleSeries>;
  trade: Reading<Trade>;
};

type Subscription = { id: string; marketId: string; interval: Interval };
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
  marketId: string,
  path: string,
  signal: AbortSignal,
  parseReading: (raw: RecordValue) => Reading<T>,
): Promise<Reading<T>> {
  try {
    const response = await fetch(api + marketPath(marketId) + path, { signal, cache: "no-store" });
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

type MarketRevisions = {
  book?: Revision;
  candles: Map<Interval, Revision>;
  tradeThrough: bigint;
};

function watchMarket(
  marketId: string,
  interval: Interval,
  revisions: MarketRevisions,
  render: (state: MarketState) => void,
) {
  const state: MarketState = {
    marketId,
    interval,
    book: { status: "notReady" },
    candles: { status: "notReady" },
    trade: { status: "notReady" },
  };
  const lifetime = new AbortController();
  const { signal } = lifetime;
  const streamTopics = new Set<Topic>();
  let candleRequest: AbortController | undefined;
  let tradeThrough = -1n;
  let wantedTradeThrough = revisions.tradeThrough;
  let tradeReadInFlight = false;
  let tradeReadTimer: number | undefined;
  let nextTradeReadAt = 0;
  let tradeRetryDelay = tradeRefreshInterval;

  function scheduleTradeRead() {
    if (tradeReadInFlight || tradeReadTimer !== undefined || signal.aborted) return;
    if (tradeThrough >= 0n && tradeThrough >= wantedTradeThrough) return;
    tradeReadTimer = window.setTimeout(() => {
      tradeReadTimer = undefined;
      tradeReadInFlight = true;
      nextTradeReadAt = performance.now() + tradeRefreshInterval;
      const deadline = AbortSignal.any([signal, AbortSignal.timeout(latestTradeReadTimeout)]);
      void read(marketId, "/trades/latest", deadline, latestTrade).then(({ data, status }) => {
        tradeReadInFlight = false;
        if (signal.aborted) return;
        const previousThrough = tradeThrough;
        if (data && data.through >= revisions.tradeThrough) {
          tradeThrough = data.through;
          revisions.tradeThrough = data.through;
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

  function loadCandles(period: Interval) {
    candleRequest?.abort();
    const request = new AbortController();
    candleRequest = request;
    void read<CandleSeries>(marketId, "/candles?interval=" + period + "&count=60", request.signal, (raw) => {
      if (raw.code !== "CANDLES_FOUND") return { status: httpStatus(raw.code) };
      if (raw.interval !== period) return { status: "unavailable" };
      const data = candleSeries(raw);
      return {
        data,
        status: BigInt(data.sequence) < BigInt(data.sourceSequence) ? "lagging" : "ready",
      };
    }).then((reading) => {
      if (request.signal.aborted || streamTopics.has("candles")) return;
      if (reading.data) {
        const previous = revisions.candles.get(period);
        if (regressed(reading.data, previous)) return;
        if (reading.data.to !== undefined || previous?.sequence !== reading.data.sequence) {
          revisions.candles.set(period, { sequence: reading.data.sequence, to: reading.data.to });
        }
      }
      state.candles = reading;
      render(state);
    });
  }

  render(state);
  void read<OrderBook>(marketId, "/order-book", signal, (raw) =>
    raw.code === "ORDER_BOOK_FOUND"
      ? { data: orderBook(raw), status: "ready" }
      : { status: httpStatus(raw.code) },
  ).then((reading) => {
    if (signal.aborted || streamTopics.has("orderBook")) return;
    if (reading.data) {
      if (regressed(reading.data, revisions.book)) return;
      revisions.book = { sequence: reading.data.sequence };
    }
    state.book = reading;
    render(state);
  });
  scheduleTradeRead();
  loadCandles(interval);

  return {
    markStreams(status: ViewStatus) {
      state.book = { ...state.book, status };
      state.candles = { ...state.candles, status };
      render(state);
    },
    setInterval(period: Interval) {
      state.interval = period;
      state.candles = { status: "notReady" };
      streamTopics.delete("candles");
      render(state);
      loadCandles(period);
    },
    applyMessage(raw: RecordValue) {
      const topic = raw.topic;
      if (topic !== "orderBook" && topic !== "candles") return false;
      if (raw.type === "status" && isSourceStatus(raw.state)) {
        if (topic === "orderBook") state.book = { ...state.book, status: raw.state };
        else state.candles = { ...state.candles, status: raw.state };
      } else if (raw.type === "snapshot" && (raw.state === "ready" || raw.state === "lagging")) {
        if (topic === "orderBook") {
          const data = orderBook(raw);
          if (regressed(data, revisions.book)) return false;
          state.book = { data, status: raw.state };
          revisions.book = { sequence: data.sequence };
        } else {
          if (raw.interval !== state.interval) return false;
          const data = candleSeries(raw, true);
          if (regressed(data, revisions.candles.get(state.interval))) return false;
          state.candles = { data, status: raw.state };
          revisions.candles.set(state.interval, { sequence: data.sequence, to: data.to });
          observeTradeSource(BigInt(data.sourceSequence));
        }
      } else {
        return false;
      }
      streamTopics.add(topic);
      render(state);
      return true;
    },
    close() {
      lifetime.abort();
      candleRequest?.abort();
      window.clearTimeout(tradeReadTimer);
    },
  };
}

export function connectMarketData(render: (state: MarketState) => void, refreshCatalog: () => void) {
  const revisionsByMarket = new Map<string, MarketRevisions>();
  let marketId: string | undefined;
  let interval: Interval = "1m";
  let view: ReturnType<typeof watchMarket> | undefined;
  let closed = false;
  let socket: WebSocket | undefined;
  let active: Subscription | undefined;
  let pending: Subscription | undefined;
  let subscriptionSequence = 0;
  let retryTimer: number | undefined;
  let catalogRetryTimer: number | undefined;
  let watchdog: number | undefined;
  let retryDelay = 250;

  function subscribe() {
    if (socket?.readyState !== WebSocket.OPEN || !marketId) return;
    const alreadySelected = pending ?? active;
    if (alreadySelected?.marketId === marketId && alreadySelected.interval === interval) return;
    pending = { id: "s" + ++subscriptionSequence, marketId, interval };
    socket.send(JSON.stringify({
      op: "replaceSubscription",
      subscriptionId: pending.id,
      marketId,
      topics,
      interval,
    }));
  }

  function handleMessage(raw: RecordValue) {
    if (raw.type === "heartbeat") return true;
    if (raw.type === "marketRevision") {
      if (raw.marketId === marketId && typeof raw.marketRevision === "string" && /^[1-9][0-9]{0,18}$/.test(raw.marketRevision)) {
        refreshCatalog();
      }
      return true;
    }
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
        // An earlier replacement may have been accepted while this request was pending.
        active = undefined;
        pending = undefined;
        view?.markStreams("unavailable");
        window.clearTimeout(catalogRetryTimer);
        if (raw.code === "marketCatalogUnavailable" || raw.code === "invalidSubscription") {
          catalogRetryTimer = window.setTimeout(refreshCatalog, 1_000);
        }
      }
      return true;
    }
    if (pending || !view || !active || raw.subscriptionId !== active.id ||
        active.marketId !== marketId || active.interval !== interval) return false;
    return view.applyMessage(raw);
  }

  function disconnect(current: WebSocket) {
    if (socket !== current) return;
    socket = undefined;
    active = undefined;
    pending = undefined;
    window.clearTimeout(watchdog);
    current.close();
    if (closed || !marketId) return;
    view?.markStreams("reconnecting");
    retryTimer = window.setTimeout(() => {
      retryTimer = undefined;
      if (marketId) open(true);
    }, retryDelay);
    retryDelay = Math.min(retryDelay * 2, 5_000);
  }

  function open(reconnecting = false) {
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
      if (reconnecting) refreshCatalog();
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

  return {
    selectMarket(next: string | undefined) {
      if (next !== marketId) {
        view?.close();
        view = undefined;
        marketId = next;
        if (next) {
          const revisions = revisionsByMarket.get(next) ?? { candles: new Map(), tradeThrough: -1n };
          revisionsByMarket.set(next, revisions);
          view = watchMarket(next, interval, revisions, render);
        }
      }
      if (!marketId) {
        window.clearTimeout(retryTimer);
        retryTimer = undefined;
        if (socket) disconnect(socket);
        return;
      }
      if (!socket && retryTimer === undefined) open();
      subscribe();
    },
    selectInterval(period: Interval) {
      if (interval === period) return;
      interval = period;
      view?.setInterval(period);
      subscribe();
    },
    close() {
      closed = true;
      view?.close();
      window.clearTimeout(retryTimer);
      window.clearTimeout(catalogRetryTimer);
      if (socket) disconnect(socket);
    },
  };
}
