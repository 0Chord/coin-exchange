import { useCallback, useEffect, useRef, useState } from "react";
import { ChartPanel } from "./components/ChartPanel";
import { LatestTradePrice } from "./components/LatestTradePrice";
import { OrderBookPanel } from "./components/OrderBookPanel";
import { PriceText } from "./components/PriceText";
import { TradingPanel } from "./components/TradingPanel";
import { priceText } from "./format";
import { marketLabel, readMarketCatalog, type CatalogReading, type MarketCatalog } from "./market-catalog";
import { connectMarketData, type MarketState } from "./market-data";

const demoUserId = import.meta.env.VITE_TRADING_DEMO_USER_ID?.trim();
const preferenceKey = "upether:market";
const notReady = { status: "notReady" } as const;
const settlesAtFormat = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "UTC",
  hourCycle: "h23",
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
});

const catalogMessages: Record<Exclude<CatalogReading["status"], "ready"> | "loading", string> = {
  loading: "마켓 목록을 불러오는 중입니다.",
  notReady: "마켓 목록을 준비하고 있습니다.",
  unavailable: "마켓 목록을 가져올 수 없습니다.",
  inconsistent: "마켓 설정을 확인하고 있습니다.",
};

function preferredMarket(): string | undefined {
  try {
    return localStorage.getItem(preferenceKey) ?? undefined;
  } catch {
    return undefined;
  }
}

export function MarketPage() {
  const [pane, setPane] = useState<"chart" | "book" | "trade">("chart");
  const [preferred, setPreferred] = useState(preferredMarket);
  const [catalogRequest, setCatalogRequest] = useState(0);
  const [list, setList] = useState<{ status: CatalogReading["status"] | "loading"; catalog?: MarketCatalog }>({ status: "loading" });
  const [marketState, setMarketState] = useState<MarketState>();
  const connection = useRef<ReturnType<typeof connectMarketData> | null>(null);
  const catalog = list.catalog;
  const market = catalog?.markets.find(({ marketId }) => marketId === preferred) ?? catalog?.markets[0];
  const marketId = market?.marketId;
  const refreshCatalog = useCallback(() => setCatalogRequest((attempt) => attempt + 1), []);

  useEffect(() => {
    const client = connectMarketData((state) => setMarketState({ ...state }), refreshCatalog);
    connection.current = client;

    function onPageHide(event: PageTransitionEvent) {
      if (!event.persisted) client.close();
    }

    window.addEventListener("pagehide", onPageHide);
    return () => {
      window.removeEventListener("pagehide", onPageHide);
      client.close();
      connection.current = null;
    };
  }, [refreshCatalog]);

  useEffect(() => {
    const request = new AbortController();
    setList((previous) => ({ ...previous, status: "loading" }));
    void readMarketCatalog(request.signal).then((result) => {
      if (request.signal.aborted) return;
      setList((previous) => {
        if (result.status !== "ready") return { ...previous, status: result.status };
        const old = previous.catalog;
        const next = result.catalog;
        if (old && (BigInt(next.configurationVersion) < BigInt(old.configurationVersion) ||
            BigInt(next.policyVersion ?? 0) < BigInt(old.policyVersion ?? 0) ||
            (old.policyVersion && next.policyVersion === old.policyVersion && next.publicHash !== old.publicHash))) {
          return { ...previous, status: "inconsistent" };
        }
        return result;
      });
    });
    return () => request.abort();
  }, [catalogRequest]);

  useEffect(() => {
    connection.current?.selectMarket(marketId);
  }, [marketId, catalog]);

  useEffect(() => {
    if (!marketId) return;
    setPreferred(marketId);
    try {
      localStorage.setItem(preferenceKey, marketId);
    } catch {
      // The in-page selection remains usable when local storage is blocked.
    }
  }, [marketId]);

  const current = marketState?.marketId === marketId ? marketState : undefined;
  const book: MarketState["book"] = current?.book ?? notReady;
  const trade = current?.trade.data;
  const bestBid = book.data?.bids[0];
  const bestAsk = book.data?.asks[0];
  const label = market ? marketLabel(market) : "현물";
  const workspace = market && (
    <div className="workspace">
      <ChartPanel
        key={market.marketId}
        market={market}
        reading={current?.candles ?? notReady}
        interval={current?.interval ?? "1m"}
        onIntervalChange={(interval) => connection.current?.selectInterval(interval)}
      />
      <OrderBookPanel market={market} reading={book} />
    </div>
  );

  return (
    <>
      <title>{market ? label + " | 업이더" : "업이더"}</title>
      <header className="top-bar">
        <div className="top-bar-inner">
          <strong className="brand">업이더</strong>
          <span className="top-section">거래소</span>
        </div>
      </header>

      <main
        className="terminal"
        data-pane={market ? pane : "trade"}
        data-book-status={book.status}
        aria-label={market ? label + " 현물 거래" : "현물 거래"}
      >
        {market && (
          <header className="market">
            <div className="market-name">
              <h1>{market.baseAssetId}<span>{" / " + market.quoteAssetId}</span></h1>
              <select
                className="market-selector"
                aria-label="마켓 선택"
                value={marketId}
                onPointerDown={refreshCatalog}
                onKeyDown={(event) => {
                  if (event.key === "Enter" || event.key === " ") refreshCatalog();
                }}
                onChange={(event) => setPreferred(event.currentTarget.value)}
              >
                {catalog?.markets.map((item) => <option key={item.marketId} value={item.marketId}>{marketLabel(item)}</option>)}
              </select>
            </div>
            <LatestTradePrice reading={current?.trade} quoteAsset={market.quoteAssetId} quoteScale={market.quoteAssetScale} />
            <dl className="market-details">
              <div>
                <dt>매수 1호가</dt>
                <dd id="best-bid"><PriceText value={bestBid ? priceText(bestBid.price, market.quoteAssetScale) : "—"} /></dd>
              </div>
              <div>
                <dt>매도 1호가</dt>
                <dd id="best-ask"><PriceText value={bestAsk ? priceText(bestAsk.price, market.quoteAssetScale) : "—"} /></dd>
              </div>
              <div>
                <dt>체결 시각</dt>
                <dd id="settled-at">{trade ? settlesAtFormat.format(trade.settledAt) + " UTC" : "—"}</dd>
              </div>
            </dl>
          </header>
        )}
        {(list.status !== "ready" && (list.status !== "loading" || !market)) && (
          <div className="market-list-status" role="status">
            {catalogMessages[list.status]}
            {list.status !== "loading" && <button type="button" onClick={refreshCatalog}>다시 불러오기</button>}
          </div>
        )}
        {list.status === "ready" && !market && <p className="market-list-status" role="status">활성 마켓이 없습니다.</p>}

        {market && (
          <nav className="mobile-panes" aria-label="거래소 보기">
            <button
              type="button"
              data-pane-button="chart"
              aria-controls="chart-panel"
              aria-pressed={pane === "chart"}
              onClick={() => setPane("chart")}
            >
              차트
            </button>
            <button
              type="button"
              data-pane-button="book"
              aria-controls="book-panel"
              aria-pressed={pane === "book"}
              onClick={() => setPane("book")}
            >
              호가
            </button>
            {demoUserId && (
              <button
                type="button"
                data-pane-button="trade"
                aria-controls="trading-panel"
                aria-pressed={pane === "trade"}
                onClick={() => setPane("trade")}
              >
                주문
              </button>
            )}
          </nav>
        )}

        {demoUserId ? (
          <TradingPanel
            userId={demoUserId}
            market={market}
            catalog={catalog}
            catalogReady={list.status === "ready"}
            refreshCatalog={refreshCatalog}
          >
            {workspace}
          </TradingPanel>
        ) : workspace}
      </main>
    </>
  );
}
