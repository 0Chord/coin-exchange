import { priceText } from "../format";
import type { Trade } from "../market-data";
import { PriceText } from "./PriceText";

type LatestTradePriceProps = {
  trade?: Trade;
  quoteAsset: string;
  idPrefix?: string;
};

export function LatestTradePrice({ trade, quoteAsset, idPrefix }: LatestTradePriceProps) {
  const price = trade ? priceText(trade.price) : "—";
  const prefix = idPrefix ? idPrefix + "-" : "";

  return (
    <div className="market-price" data-wide={price.length > 14}>
      <div className="caption">최근 정산 체결가</div>
      <div className="last-price">
        <strong id={prefix + "last-price"}><PriceText value={price} /></strong>{" "}<span>{quoteAsset}</span>
      </div>
    </div>
  );
}
