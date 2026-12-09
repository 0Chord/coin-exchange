import { useState, type CSSProperties } from "react";
import { priceText, quantityText } from "../format";
import { marketLabel, type Market } from "../market-catalog";
import type { Level, OrderBook, Reading } from "../market-data";
import { MarketStatus } from "./MarketStatus";
import { PriceText } from "./PriceText";

const depths = [5, 10] as const;

type OrderBookPanelProps = {
  market: Market;
  reading: Reading<OrderBook>;
  idPrefix?: string;
};

function totalQuantity(levels: Level[]) {
  return levels.reduce((total, level) => total + BigInt(level.quantity), 0n);
}

function bookRows(levels: Level[], side: "ask" | "bid", maximum: bigint, count: number, market: Market) {
  let cumulative = 0n;
  const rows = levels.map((level) => {
    cumulative += BigInt(level.quantity);
    const percent = Number(cumulative * 1000n / maximum) / 10;
    return (
      <tr key={level.price} className={`level ${side}`} style={{ "--depth": `${percent}%` } as CSSProperties}>
        <td><PriceText value={priceText(level.price, market.quoteAssetScale)} /></td>
        <td><PriceText value={quantityText(level.quantity, market.baseAssetScale)} /></td>
        <td><PriceText value={quantityText(cumulative, market.baseAssetScale)} /></td>
      </tr>
    );
  });
  const placeholders = Array.from({ length: count - levels.length }, (_, index) => (
    <tr key={`empty-${index}`} className="level placeholder"><td>—</td><td>—</td><td>—</td></tr>
  ));

  return side === "ask" ? [...placeholders, ...rows.reverse()] : [...rows, ...placeholders];
}

export function OrderBookPanel({
  market,
  reading,
  idPrefix,
}: OrderBookPanelProps) {
  const [depth, setDepth] = useState<5 | 10>(5);
  const asks = reading.data?.asks.slice(0, depth) ?? [];
  const bids = reading.data?.bids.slice(0, depth) ?? [];
  const askTotal = totalQuantity(asks);
  const bidTotal = totalQuantity(bids);
  const maximum = (askTotal > bidTotal ? askTotal : bidTotal) || 1n;
  const ask = asks[0];
  const bid = bids[0];
  const spread = ask && bid ? priceText(BigInt(ask.price) - BigInt(bid.price), market.quoteAssetScale) : "—";
  const empty = reading.status === "ready" && reading.data !== undefined && !asks.length && !bids.length;
  const prefix = idPrefix ? idPrefix + "-" : "";
  const titleId = prefix + "book-title";

  return (
    <section className="book" id={prefix + "book-panel"} aria-labelledby={titleId}>
      <div className="panel-heading">
        <h2 id={titleId}>공개 호가</h2>
        <MarketStatus id={prefix + "book-status"} status={reading.status} />
      </div>
      <div className="book-depth" role="group" aria-label="호가 깊이">
        {depths.map((value) => (
          <button key={value} type="button" data-depth={value} aria-pressed={depth === value} onClick={() => setDepth(value)}>
            {value + "호가"}
          </button>
        ))}
      </div>
      <p className="empty-book" id={prefix + "empty-book"} hidden={!empty}>표시할 호가가 없습니다.</p>
      <table className="book-table" aria-label={marketLabel(market) + " 공개 호가"} hidden={empty}>
        <colgroup><col className="price-column" /><col /><col /></colgroup>
        <thead>
          <tr>
            <th scope="col">가격 <span>{market.quoteAssetId}</span></th>
            <th scope="col">수량 <span>{market.baseAssetId}</span></th>
            <th scope="col">누적 <span>{market.baseAssetId}</span></th>
          </tr>
        </thead>
        <tbody id={prefix + "asks"} aria-label="매도 호가">{bookRows(asks, "ask", maximum, depth, market)}</tbody>
        <tbody className="spread">
          <tr>
            <td colSpan={3}>
              <div>
                <span>매도 / 매수</span>
                <span>스프레드 <strong id={prefix + "spread"}><PriceText value={spread} /></strong></span>
              </div>
            </td>
          </tr>
        </tbody>
        <tbody id={prefix + "bids"} aria-label="매수 호가">{bookRows(bids, "bid", maximum, depth, market)}</tbody>
      </table>
    </section>
  );
}
