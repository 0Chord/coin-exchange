import { useEffect, useRef, useState } from "react";
import { ChartPanel } from "./components/ChartPanel";
import { LatestTradePrice } from "./components/LatestTradePrice";
import { OrderBookPanel } from "./components/OrderBookPanel";
import { PriceText } from "./components/PriceText";
import { TradingPanel } from "./components/TradingPanel";
import { priceText } from "./format";
import { connectMarketData, type MarketState } from "./market-data";

const baseAsset = "BTC";
const quoteAsset = "USDT";
const marketLabel = baseAsset + "/" + quoteAsset;
const demoUserId = import.meta.env.VITE_TRADING_DEMO_USER_ID?.trim();
const notReady = { status: "notReady" } as const;
const settlesAtFormat = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "UTC",
  hourCycle: "h23",
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
});

export function MarketPage() {
  const [pane, setPane] = useState<"chart" | "book" | "trade">("chart");
  const [marketState, setMarketState] = useState<MarketState>();
  const market = useRef<ReturnType<typeof connectMarketData> | null>(null);

  useEffect(() => {
    const connection = connectMarketData((state) => setMarketState({ ...state }));
    market.current = connection;

    function onPageHide(event: PageTransitionEvent) {
      if (!event.persisted) connection.close();
    }

    window.addEventListener("pagehide", onPageHide);
    return () => {
      window.removeEventListener("pagehide", onPageHide);
      connection.close();
      market.current = null;
    };
  }, []);

  const book: MarketState["book"] = marketState?.book ?? notReady;
  const trade = marketState?.trade.data;
  const bestBid = book.data?.bids[0];
  const bestAsk = book.data?.asks[0];
  const workspace = (
    <div className="workspace">
      <ChartPanel
        marketLabel={marketLabel}
        reading={marketState?.candles ?? notReady}
        interval={marketState?.interval ?? "1m"}
        onIntervalChange={(interval) => market.current?.selectInterval(interval)}
      />
      <OrderBookPanel marketLabel={marketLabel} baseAsset={baseAsset} quoteAsset={quoteAsset} reading={book} />
    </div>
  );

  return (
    <>
      <header className="top-bar">
        <div className="top-bar-inner">
          <strong className="brand">업이더</strong>
          <span className="top-section">거래소</span>
        </div>
      </header>

      <main
        className="terminal"
        data-pane={pane}
        data-book-status={book.status}
        aria-label={marketLabel + " 현물 거래"}
      >
        <header className="market">
          <div className="market-name">
            <h1>{baseAsset}<span>{" / " + quoteAsset}</span></h1>
            <span>비트코인</span>
          </div>
          <LatestTradePrice trade={trade} quoteAsset={quoteAsset} />
          <dl className="market-details">
            <div>
              <dt>매수 1호가</dt>
              <dd id="best-bid"><PriceText value={bestBid ? priceText(bestBid.price) : "—"} /></dd>
            </div>
            <div>
              <dt>매도 1호가</dt>
              <dd id="best-ask"><PriceText value={bestAsk ? priceText(bestAsk.price) : "—"} /></dd>
            </div>
            <div>
              <dt>체결 시각</dt>
              <dd id="settled-at">{trade ? settlesAtFormat.format(trade.settledAt) + " UTC" : "—"}</dd>
            </div>
          </dl>
        </header>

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

        {demoUserId ? <TradingPanel userId={demoUserId}>{workspace}</TradingPanel> : workspace}
      </main>
    </>
  );
}
