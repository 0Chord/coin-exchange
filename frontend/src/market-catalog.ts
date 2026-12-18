import krwV1 from "../../engineering/examples/krw-v1.json";

type PriceBand = { fromInclusive: bigint; tick: bigint };

export type OrderPolicy = {
  id: "KRW_V1" | "PUBLISHED";
  minimumAmount: bigint;
  maximumAmount: bigint;
  priceBands: PriceBand[];
};

export type OrderLimit = {
  orderType: "LIMIT" | "MARKET";
  side: "BUY" | "SELL";
  allowed: string[];
  minimumAmount?: bigint;
  maximumAmount?: bigint;
};

type MarketRules = {
  marketRevision: string;
  status: string;
  assetsEnabled: boolean;
  entryStep: string;
  priceBands: PriceBand[];
  limits: OrderLimit[];
  marketOrderProtectionBps?: number;
};

export type Market = {
  marketId: string;
  baseAssetId: string;
  quoteAssetId: string;
  baseAssetScale: number;
  quoteAssetScale: number;
  priceTick: string;
  quantityStep: string;
  marketOrderEnabled: boolean;
  orderPolicy?: OrderPolicy;
  rules?: MarketRules;
};

export type MarketCatalog = {
  configurationVersion: string;
  policyVersion?: string;
  publicHash?: string;
  markets: Market[];
};

export type CatalogReading =
  | { status: "ready"; catalog: MarketCatalog }
  | { status: "notReady" | "unavailable" | "inconsistent" };

export const maxLong = 9_223_372_036_854_775_807n;

export function marketPath(marketId: string): string {
  return "/markets/" + encodeURIComponent(marketId);
}

export function marketLabel({ baseAssetId, quoteAssetId }: Market): string {
  return baseAssetId + "/" + quoteAssetId;
}

function object(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function identifier(value: unknown): value is string {
  return typeof value === "string" && value.length <= 256 && value.trim() === value && value.length > 0;
}

function scale(value: unknown): value is number {
  return typeof value === "number" && Number.isInteger(value) && value >= 0 && value <= 18;
}

function positiveLong(value: unknown): value is string {
  return typeof value === "string" && /^[1-9]\d{0,18}$/.test(value) && BigInt(value) <= maxLong;
}

function orderPolicy(value: unknown, market: Market): OrderPolicy {
  if (!object(value) || value.id !== "KRW_V1" || market.quoteAssetId !== "KRW" || market.quoteAssetScale !== 8 ||
      value.minimumAmount !== krwV1.minimumAmount || value.maximumAmount !== krwV1.maximumAmount ||
      !Array.isArray(value.priceBands) || value.priceBands.length === 0) {
    throw new TypeError("주문 정책을 읽을 수 없습니다.");
  }
  const unit = 10n ** BigInt(market.baseAssetScale);
  const step = BigInt(market.quantityStep);
  const expected = krwV1.priceBands.filter((band) => BigInt(band.tick) * step % unit === 0n);
  if (value.priceBands.length !== expected.length || market.priceTick !== expected[0]?.tick ||
      BigInt(expected[0].fromInclusive) * step / unit > BigInt(value.maximumAmount)) {
    throw new TypeError("호가 구간과 주문 단위가 일치하지 않습니다.");
  }
  const priceBands = value.priceBands.map((band: unknown, index: number) => {
    if (!object(band) || band.fromInclusive !== expected[index].fromInclusive || band.tick !== expected[index].tick) {
      throw new TypeError("호가 구간을 읽을 수 없습니다.");
    }
    return { fromInclusive: BigInt(band.fromInclusive), tick: BigInt(band.tick) };
  });
  return { id: value.id, minimumAmount: BigInt(value.minimumAmount), maximumAmount: BigInt(value.maximumAmount), priceBands };
}

function publishedLimit(value: unknown): OrderLimit {
  if (!object(value)) throw new TypeError("주문 조건이 필요합니다.");
  const { orderType, side, allowed, minimumAmount, maximumAmount } = value;
  if ((side !== "BUY" && side !== "SELL") || (orderType !== "LIMIT" && orderType !== "MARKET") ||
      !Array.isArray(allowed) || !allowed.length || new Set(allowed).size !== allowed.length ||
      !allowed.every((tif) => ["GTC", "IOC", "FOK", "GTD"].includes(tif) && (orderType === "LIMIT" || tif === "IOC"))) {
    throw new TypeError("허용 주문 조건을 읽을 수 없습니다.");
  }
  if (minimumAmount === undefined && maximumAmount === undefined) return { orderType, side, allowed };
  if (!positiveLong(minimumAmount) || !positiveLong(maximumAmount) || BigInt(minimumAmount) > BigInt(maximumAmount)) {
    throw new TypeError("주문 금액 한도를 읽을 수 없습니다.");
  }
  return { orderType, side, allowed, minimumAmount: BigInt(minimumAmount), maximumAmount: BigInt(maximumAmount) };
}

function publishedRules(value: unknown, market: Market): MarketRules {
  if (!object(value)) throw new TypeError("신규 주문 조건이 필요합니다.");
  const { marketRevision, status, assetsEnabled, entryStep, limits, marketOrderProtectionBps: protection } = value;
  const step = BigInt(market.quantityStep);
  const unit = 10n ** BigInt(market.baseAssetScale);
  if (market.orderPolicy || !positiveLong(marketRevision) || !positiveLong(entryStep) || BigInt(entryStep) % step !== 0n ||
      typeof status !== "string" || !["PREPARING", "OPEN", "CANCEL_ONLY", "RETIRED"].includes(status) ||
      typeof assetsEnabled !== "boolean" || !Array.isArray(limits) || !limits.length ||
      !Array.isArray(value.priceBands) || !value.priceBands.length) {
    throw new TypeError("신규 주문 조건을 확인할 수 없습니다.");
  }
  const parsed = limits.map(publishedLimit);
  if (new Set(parsed.map((l) => l.orderType + l.side)).size !== parsed.length ||
      market.marketOrderEnabled !== parsed.some((l) => l.orderType === "MARKET") ||
      (market.marketOrderEnabled ? typeof protection !== "number" || !Number.isInteger(protection) || protection < 0 || protection > 9999
        : protection !== undefined)) throw new TypeError("시장가 조건이 일치하지 않습니다.");
  const priceBands: PriceBand[] = [];
  for (const band of value.priceBands) {
    if (!object(band) || !positiveLong(band.tick) || !positiveLong(band.fromInclusive)) throw new TypeError("호가 구간이 필요합니다.");
    const tick = BigInt(band.tick);
    const fromInclusive = BigInt(band.fromInclusive);
    const previous = priceBands.at(-1);
    if (fromInclusive % tick || tick * step % unit ||
        (previous ? previous.fromInclusive >= fromInclusive || tick % previous.tick !== 0n : market.priceTick !== band.tick)) {
      throw new TypeError("호가표와 체결 단위가 일치하지 않습니다.");
    }
    priceBands.push({ tick, fromInclusive });
  }
  const firstCost = priceBands[0].fromInclusive * BigInt(entryStep) / unit;
  if (parsed.some((limit) => firstCost > (limit.maximumAmount ?? maxLong))) throw new TypeError("주문 단위가 한도를 넘습니다.");
  return { marketRevision, status, assetsEnabled, entryStep, priceBands, limits: parsed,
    marketOrderProtectionBps: typeof protection === "number" ? protection : undefined };
}

function market(value: unknown): Market {
  if (!object(value)) throw new TypeError("마켓 설정이 필요합니다.");
  const { marketId, baseAssetId, quoteAssetId, baseAssetScale, quoteAssetScale, priceTick, quantityStep, marketOrderEnabled } = value;
  if (!identifier(marketId) || !identifier(baseAssetId) || !identifier(quoteAssetId) || baseAssetId === quoteAssetId ||
      !scale(baseAssetScale) || !scale(quoteAssetScale) || !positiveLong(priceTick) || !positiveLong(quantityStep) ||
      typeof marketOrderEnabled !== "boolean") {
    throw new TypeError("마켓 설정을 읽을 수 없습니다.");
  }
  const result: Market = { marketId, baseAssetId, quoteAssetId, baseAssetScale, quoteAssetScale, priceTick, quantityStep, marketOrderEnabled };
  if (value.orderPolicy !== undefined) result.orderPolicy = orderPolicy(value.orderPolicy, result);
  if (value.rules !== undefined) result.rules = publishedRules(value.rules, result);
  return result;
}

function catalog(value: unknown): MarketCatalog {
  if (!object(value) || !positiveLong(value.configurationVersion) || !Array.isArray(value.markets)) {
    throw new TypeError("활성 마켓 목록을 읽을 수 없습니다.");
  }
  const markets = value.markets.map(market);
  const ids = new Set<string>();
  const assetScales = new Map<string, number>();
  for (const entry of markets) {
    if (ids.has(entry.marketId)) throw new TypeError("중복 마켓이 있습니다.");
    ids.add(entry.marketId);
    for (const [asset, decimals] of [[entry.baseAssetId, entry.baseAssetScale], [entry.quoteAssetId, entry.quoteAssetScale]] as const) {
      const current = assetScales.get(asset);
      if (current !== undefined && current !== decimals) throw new TypeError("자산 자릿수가 일치하지 않습니다.");
      assetScales.set(asset, decimals);
    }
  }
  const { policyVersion, publicHash } = value;
  if (policyVersion === undefined && publicHash === undefined && !markets.some((item) => item.rules)) {
    return { configurationVersion: value.configurationVersion, markets };
  }
  if (!positiveLong(policyVersion) || typeof publicHash !== "string" || !/^[0-9a-f]{64}$/.test(publicHash) ||
      !markets.length || !markets.every((item) => item.rules)) throw new TypeError("정책 버전이 일치하지 않습니다.");
  return { configurationVersion: value.configurationVersion, markets, policyVersion, publicHash };
}

export async function readMarketCatalog(signal: AbortSignal): Promise<CatalogReading> {
  try {
    const response = await fetch("/api/trading/v3/markets", {
      headers: { Accept: "application/vnd.exchange.trading-policy.v1+json, application/json;q=0.9" },
      cache: "no-store",
      signal: AbortSignal.any([signal, AbortSignal.timeout(4_000)]),
    });
    const value: unknown = await response.json();
    if (response.status === 200) return { status: "ready", catalog: catalog(value) };
    if (response.status === 503 && object(value)) {
      if (value.code === "QUERY_NOT_READY") return { status: "notReady" };
      if (value.code === "QUERY_INCONSISTENT") return { status: "inconsistent" };
    }
  } catch {
    return { status: "unavailable" };
  }
  return { status: "unavailable" };
}
