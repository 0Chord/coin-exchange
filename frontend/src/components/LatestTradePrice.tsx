import { priceText } from "../format";
import type { Reading, Trade } from "../market-data";
import { marketStatusText } from "./MarketStatus";
import { PriceText } from "./PriceText";

type LatestTradePriceProps = {
  reading?: Reading<Trade>;
  quoteAsset: string;
  quoteScale: number;
  idPrefix?: string;
};

export function LatestTradePrice({ reading, quoteAsset, quoteScale, idPrefix }: LatestTradePriceProps) {
  const trade = reading?.data;
  const price = trade ? priceText(trade.price, quoteScale) : "—";
  const status = reading?.status ?? "notReady";
  const prefix = idPrefix ? idPrefix + "-" : "";

  return (
    <div className="market-price" data-wide={price.length > 14}>
      <div className="caption">
        최근 정산 체결가
        {status !== "ready" && <span className="market-price-status"> {marketStatusText(status)}</span>}
        {status === "ready" && !trade && <span className="market-price-status"> 체결 없음</span>}
      </div>
      <div className="last-price">
        <strong id={prefix + "last-price"}><PriceText value={price} /></strong>{" "}<span>{quoteAsset}</span>
      </div>
    </div>
  );
}
