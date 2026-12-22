import { createServer } from "node:http";
import { LosslessNumber, stringify } from "lossless-json";
import { WebSocketServer } from "ws";
import { handleTradingFixture } from "./trading-fixture.mjs";

const port = Number(process.env.FIXTURE_PORT ?? 17843);
const api = "/api/trading/v3";
const marketPath = api + "/markets/";
const defaultMarket = {
  marketId: "BTC-USDT", baseAssetId: "BTC", quoteAssetId: "USDT",
  baseAssetScale: 8, quoteAssetScale: 6, priceTick: "5", quantityStep: "20000000", marketOrderEnabled: true,
};
const marketPrices = {
  "BTC-KRW": "10000000000000000",
  "PEPE-KRW": "6000",
  "SUI-BTC": "1250000",
  "SUI-KRW": "2400",
  "SUI-USDT": "2000000",
};
const baseTime = Date.parse("2026-12-07T05:32:00Z");
const minute = 60_000;
const monday = Date.UTC(1970, 0, 5);
const durations = { "1m": 1, "5m": 5, "15m": 15, "1h": 60, "1d": 1440, "1w": 10_080 };
const anchorPrices = [67190, 67202, 67172, 67188, 67218, 67227, 67208, 67243, 67220, 67263, 67289, 67272, 67247, 67248.6];

function bucket(interval, offset) {
  const date = new Date(baseTime);
  if (interval === "1y") return Date.UTC(date.getUTCFullYear() + offset, 0);
  if (interval === "1mo") return Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + offset);
  const width = (durations[interval] ?? 1) * minute;
  const origin = interval === "1w" ? monday : 0;
  return origin + (Math.floor((baseTime - origin) / width) + offset) * width;
}

function candles(interval) {
  const prices = Array.from({ length: 60 }, (_, index) => {
    const offset = index * (anchorPrices.length - 1) / 59;
    const left = Math.floor(offset);
    return Math.round(1_000_000 * (
      anchorPrices[left] + ((anchorPrices[left + 1] ?? anchorPrices[left]) - anchorPrices[left]) *
      (offset - left) + Math.sin(index * 2) * (59 - index) / 5
    ));
  });
  return prices.map((close, index) => {
    if (index === 22 || index === 42) return undefined;
    const open = prices[index - 1] ?? close - 3_000_000;
    return {
      startedAt: new Date(bucket(interval, index - 59)).toISOString(),
      open: String(open),
      high: String(Math.max(open, close) + (3 + index % 6) * 1_000_000),
      low: String(Math.min(open, close) - (2 + index % 4) * 1_000_000),
      close: String(close),
      volume: String(2_000_000 + ((index * 713) % 91) * 75_000),
    };
  }).filter(Boolean);
}

function levels(side) {
  return Array.from({ length: 10 }, (_, index) => ({
    price: String(side === "ask" ? 67_248_600_000 + index * 100_000 : 67_248_400_000 - index * 100_000),
    quantity: String([7_400_000, 10_400_000, 6_900_000, 12_800_000, 21_100_000, 11_800_000][index % 6] +
      (side === "ask" ? 1_300_000 : 0)),
  }));
}

function defaultState() {
  return {
    pauseSnapshots: false,
    subscriptions: 0,
    subscriptionRequests: [],
    catalog: { configurationVersion: "1", markets: [defaultMarket] },
    catalogCode: undefined,
    emptyMarkets: new Set(),
    hosts: [],
    originMismatches: 0,
    book: { asOfMatchingResultSequence: "103", asks: levels("ask"), bids: levels("bid") },
  };
}
let state = defaultState();

const sockets = new WebSocketServer({ noServer: true });
const clients = new Map();

function send(socket, frame) {
  if (socket.readyState === 1) socket.send(JSON.stringify(frame));
}

function bookFor(marketId) {
  if (marketId === defaultMarket.marketId) return state.book;
  const price = marketPrices[marketId] ?? "1000000";
  const bids = state.emptyMarkets.has(marketId) ? [] : [{ price, quantity: "1000000000" }];
  return { asOfMatchingResultSequence: "1", asks: [], bids };
}

function candlesFor(marketId, interval) {
  if (marketId === defaultMarket.marketId) return candles(interval);
  if (state.emptyMarkets.has(marketId)) return [];
  const price = marketPrices[marketId] ?? "1000000";
  return [{
    startedAt: new Date(bucket(interval, 0)).toISOString(),
    open: price, high: price, low: price, close: price, volume: "1000000000",
  }];
}

function settlementThrough(marketId) {
  return marketId === defaultMarket.marketId ? "10" : "1";
}

function sendSnapshots(socket, subscription) {
  const { id, interval, marketId } = subscription;
  send(socket, { type: "snapshot", subscriptionId: id, topic: "orderBook", state: "ready", ...bookFor(marketId) });
  send(socket, {
    type: "snapshot",
    subscriptionId: id,
    topic: "candles",
    state: "ready",
    interval,
    from: new Date(bucket(interval, -59)).toISOString(),
    to: new Date(bucket(interval, 1)).toISOString(),
    asOfSettlementResultSequence: settlementThrough(marketId),
    sourceSettlementResultSequence: settlementThrough(marketId),
    candles: candlesFor(marketId, interval),
  });
}

sockets.on("connection", (socket, request) => {
  clients.set(socket, undefined);
  if (request.headers.host !== new URL(request.headers.origin).host) state.originMismatches++;
  if (!state.hosts.includes(request.headers.host)) state.hosts.push(request.headers.host);
  socket.on("message", (raw) => {
    const msg = JSON.parse(raw.toString());
    if (state.catalogCode) {
      send(socket, { type: "error", subscriptionId: msg.subscriptionId, code: "marketCatalogUnavailable" });
      return;
    }
    if (msg.op !== "replaceSubscription" || !state.catalog.markets.some(({ marketId }) => marketId === msg.marketId) ||
        !Array.isArray(msg.topics) || !msg.topics.includes("orderBook") || !msg.topics.includes("candles") ||
        !(msg.interval in durations || msg.interval === "1mo" || msg.interval === "1y")) {
      send(socket, { type: "error", subscriptionId: msg.subscriptionId, code: "invalidSubscription" });
      return;
    }
    state.subscriptions++;
    const subscription = { id: msg.subscriptionId, marketId: msg.marketId, interval: msg.interval };
    state.subscriptionRequests.push(subscription);
    clients.set(socket, subscription);
    send(socket, { type: "subscribed", subscriptionId: subscription.id });
    if (!state.pauseSnapshots) sendSnapshots(socket, subscription);
  });
  socket.on("close", () => clients.delete(socket));
  socket.on("error", () => socket.terminate());
});

setInterval(() => {
  for (const socket of clients.keys()) send(socket, { type: "heartbeat" });
}, 10_000).unref();

function json(response, value, status = 200) {
  response.writeHead(status, { "Content-Type": "application/json" });
  response.end(stringify(value));
}

const raw = (value) => new LosslessNumber(value);

const server = createServer(async (request, response) => {
  const url = new URL(request.url, `http://127.0.0.1:${port}`);
  if (await handleTradingFixture(request, response, url, json)) return;
  if (url.pathname === "/__fixture") {
    if (request.method === "POST") {
      let body = "";
      for await (const chunk of request) body += chunk.toString();
      const command = JSON.parse(body);
      if (command.op === "reset") {
        for (const socket of clients.keys()) socket.terminate();
        clients.clear();
        state = defaultState();
      }
      if (command.op === "pauseSnapshots") state.pauseSnapshots = command.enabled;
      if (command.op === "setCatalog") {
        state.catalog = command.catalog ?? state.catalog;
        state.catalogCode = command.code;
      }
      if (command.op === "emptyMarket") state.emptyMarkets.add(command.marketId);
      if (command.op === "disconnect") {
        for (const socket of clients.keys()) socket.close(1012);
      }
      if (command.op === "frame") {
        for (const [socket, active] of clients) {
          if (active) send(socket, { subscriptionId: active.id, ...command.frame });
        }
      }
    }
    return json(response, {
      subscribers: [...clients.values()].filter(Boolean).length,
      connections: clients.size,
      subscriptions: state.subscriptions,
      subscriptionRequests: state.subscriptionRequests,
      hosts: state.hosts,
      originMismatches: state.originMismatches,
    });
  }
  if (url.pathname === api + "/markets") {
    return state.catalogCode ? json(response, { code: state.catalogCode }, 503) : json(response, state.catalog);
  }
  const [, marketId, resource] = /^(.+?)\/(.*)$/.exec(url.pathname.slice(marketPath.length)) ?? [];
  const market = url.pathname.startsWith(marketPath) && state.catalog.markets.some((entry) => entry.marketId === marketId);
  if (market && resource === "trades/latest") {
    if (state.emptyMarkets.has(marketId)) {
      return json(response, { code: "NO_SETTLED_TRADE_AS_OF", asOfSettlementResultSequence: raw(settlementThrough(marketId)) });
    }
    return json(response, {
      code: "LATEST_SETTLED_TRADE",
      asOfSettlementResultSequence: raw(settlementThrough(marketId)),
      trade: { price: raw(marketPrices[marketId] ?? "67248600000"), quantity: raw("7400000"), settledAt: "2026-12-07T05:32:18Z" },
    });
  }
  if (market && resource === "order-book") {
    const book = bookFor(marketId);
    return json(response, {
      code: "ORDER_BOOK_FOUND",
      asOfMatchingResultSequence: raw(book.asOfMatchingResultSequence),
      asks: book.asks.map(({ price, quantity }) => ({ price: raw(price), quantity })),
      bids: book.bids.map(({ price, quantity }) => ({ price: raw(price), quantity })),
    });
  }
  if (market && resource === "candles") {
    const interval = url.searchParams.get("interval") ?? "1m";
    return json(response, {
      code: "CANDLES_FOUND",
      interval,
      asOfSettlementResultSequence: raw(settlementThrough(marketId)),
      sourceSettlementResultSequence: raw(settlementThrough(marketId)),
      candles: candlesFor(marketId, interval).map(({ startedAt, open, high, low, close, volume }) => ({
        startedAt, open: raw(open), high: raw(high), low: raw(low), close: raw(close), volume,
      })),
    });
  }
  json(response, { error: "unknown fixture route" }, 404);
});

server.on("upgrade", (request, socket, head) => {
  if (request.url !== api + "/market-data/ws") {
    socket.destroy();
    return;
  }
  sockets.handleUpgrade(request, socket, head, (connection) => sockets.emit("connection", connection, request));
});
server.listen(port, "127.0.0.1", () => console.log(`Fixture API listening on http://127.0.0.1:${port}`));
