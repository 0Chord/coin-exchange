import krwV1 from "../../engineering/examples/krw-v1.json";

type PriceBand = { fromInclusive: bigint; tick: bigint };

export type OrderPolicy = {
  id: "KRW_V1";
  minimumAmount: bigint;
  maximumAmount: bigint;
  priceBands: PriceBand[];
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
};

export type MarketCatalog = { configurationVersion: string; markets: Market[] };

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
  return { configurationVersion: value.configurationVersion, markets };
}

export async function readMarketCatalog(signal: AbortSignal): Promise<CatalogReading> {
  try {
    const response = await fetch("/api/trading/v3/markets", {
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
