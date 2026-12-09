export type Market = {
  marketId: string;
  baseAssetId: string;
  quoteAssetId: string;
  baseAssetScale: number;
  quoteAssetScale: number;
  priceTick: string;
  quantityStep: string;
  marketOrderEnabled: boolean;
};

export type MarketCatalog = { configurationVersion: string; markets: Market[] };

export type CatalogReading =
  | { status: "ready"; catalog: MarketCatalog }
  | { status: "notReady" | "unavailable" | "inconsistent" };

const maxLong = 9_223_372_036_854_775_807n;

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

function market(value: unknown): Market {
  if (!object(value)) throw new TypeError("마켓 설정이 필요합니다.");
  const { marketId, baseAssetId, quoteAssetId, baseAssetScale, quoteAssetScale, priceTick, quantityStep, marketOrderEnabled } = value;
  if (!identifier(marketId) || !identifier(baseAssetId) || !identifier(quoteAssetId) || baseAssetId === quoteAssetId ||
      !scale(baseAssetScale) || !scale(quoteAssetScale) || !positiveLong(priceTick) || !positiveLong(quantityStep) ||
      typeof marketOrderEnabled !== "boolean") {
    throw new TypeError("마켓 설정을 읽을 수 없습니다.");
  }
  return { marketId, baseAssetId, quoteAssetId, baseAssetScale, quoteAssetScale, priceTick, quantityStep, marketOrderEnabled };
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
