import { useState, type FormEvent, type ReactNode } from "react";
import { priceText, quantityText } from "../format";
import type { Market } from "../market-catalog";
import { parseTradingAmount, type OrderInput, type TradeBalance, type TradeReading } from "../trading-client";
import { PriceText } from "./PriceText";

type Props = {
  market: Market;
  balances: ReadonlyMap<string, TradeReading<TradeBalance>>;
  disabled: boolean;
  commandStatus: ReactNode;
  onOrder: (input: OrderInput) => void;
};

export function OrderEntry({ market, balances, disabled, commandStatus, onOrder }: Props) {
  const [side, setSide] = useState<OrderInput["side"]>("BUY");
  const [orderType, setOrderType] = useState<OrderInput["orderType"]>("LIMIT");
  const [timeInForce, setTimeInForce] = useState<OrderInput["timeInForce"]>("GTC");
  const [price, setPrice] = useState("");
  const [quantity, setQuantity] = useState("");
  const [budget, setBudget] = useState("");
  const [expiry, setExpiry] = useState("");
  const [error, setError] = useState<string>();

  const marketBuy = orderType === "MARKET" && side === "BUY";
  const limit = orderType === "LIMIT";
  const goodTillDate = limit && timeInForce === "GTD";

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const input: OrderInput = { side, orderType, timeInForce: limit ? timeInForce : "IOC" };
    if (limit) {
      input.price = parseTradingAmount(price, market.quoteAssetScale);
      if (!input.price) {
        setError("가격은 소수점 " + market.quoteAssetScale + "자리 이내의 양수여야 합니다.");
        return;
      }
      if (BigInt(input.price) % BigInt(market.priceTick) !== 0n) {
        setError("마켓의 호가 간격에 맞춰 가격을 입력하세요.");
        return;
      }
    }
    if (marketBuy) {
      input.quoteBudget = parseTradingAmount(budget, market.quoteAssetScale);
      if (!input.quoteBudget) {
        setError("예산은 소수점 " + market.quoteAssetScale + "자리 이내의 양수여야 합니다.");
        return;
      }
    } else {
      input.quantity = parseTradingAmount(quantity, market.baseAssetScale);
      if (!input.quantity) {
        setError("수량은 소수점 " + market.baseAssetScale + "자리 이내의 양수여야 합니다.");
        return;
      }
      if (BigInt(input.quantity) % BigInt(market.quantityStep) !== 0n) {
        setError("마켓의 수량 간격에 맞춰 입력하세요.");
        return;
      }
    }
    if (goodTillDate) {
      const expiresAt = new Date(expiry);
      if (!Number.isFinite(expiresAt.getTime()) || expiresAt.getTime() <= Date.now()) {
        setError("현재보다 나중인 만료 시각을 입력하세요.");
        return;
      }
      input.expiresAt = expiresAt.toISOString();
    }
    setError(undefined);
    onOrder(input);
  }

  function update(change: () => void) {
    setError(undefined);
    change();
  }

  return (
    <section className="trade-entry" aria-labelledby="trade-entry-heading">
      <h2 id="trade-entry-heading" className="trade-heading">주문 입력</h2>
      <div className="trade-balances" aria-label="자산 잔고">
        {[
          { asset: market.baseAssetId, scale: market.baseAssetScale },
          { asset: market.quoteAssetId, scale: market.quoteAssetScale },
        ].map(({ asset, scale }) => {
          const reading = balances.get(asset) ?? { status: "waiting" };
          const format = (value: string) => asset === market.baseAssetId ? quantityText(value, scale) : priceText(value, scale);
          return (
            <div className="trade-balance" key={asset} role="group" aria-label={asset + " 잔고"}>
              <strong>{asset}</strong>
              {reading.data ? (
                <dl className="trade-balance-values">
                  <div><dt>사용 가능</dt><dd><PriceText value={format(reading.data.available)} /></dd></div>
                  <div><dt>예약 중</dt><dd><PriceText value={format(reading.data.reserved)} /></dd></div>
                </dl>
              ) : null}
              {reading.status === "missing" && <p>잔고 없음</p>}
              {reading.status === "waiting" && <p>{reading.data ? "잔고 갱신 대기 중" : "잔고 조회 중"}</p>}
              {reading.status === "unavailable" && <p>{reading.data ? "최근 조회 잔고 · 갱신 실패" : "잔고 조회 불가"}</p>}
            </div>
          );
        })}
      </div>
      <form className="trade-form" onSubmit={submit}>
        <fieldset disabled={disabled}>
          <div className="trade-choice trade-sides" role="group" aria-label="주문 방향">
            <button type="button" className="trade-buy" aria-pressed={side === "BUY"} onClick={() => update(() => setSide("BUY"))}>매수</button>
            <button type="button" className="trade-sell" aria-pressed={side === "SELL"} onClick={() => update(() => setSide("SELL"))}>매도</button>
          </div>
          <div className="trade-choice trade-types" role="group" aria-label="주문 방식">
            <button type="button" aria-pressed={limit} onClick={() => update(() => setOrderType("LIMIT"))}>지정가</button>
            <button type="button" disabled={!market.marketOrderEnabled} aria-pressed={!limit} onClick={() => update(() => setOrderType("MARKET"))}>시장가</button>
          </div>
          <div className="trade-fields">
            {limit && (
              <label className="trade-field" htmlFor="trade-time-in-force">
                <span>체결 조건</span>
                <select id="trade-time-in-force" value={timeInForce} onChange={(event) => update(() => setTimeInForce(event.target.value as OrderInput["timeInForce"]))}>
                  <option value="GTC">GTC · 취소 전까지</option>
                  <option value="IOC">IOC · 즉시 체결 후 잔량 취소</option>
                  <option value="FOK">FOK · 즉시 전량 체결 또는 취소</option>
                  <option value="GTD">GTD · 지정한 시각까지</option>
                </select>
              </label>
            )}
            {limit && (
              <div className="trade-field">
                <label htmlFor="trade-price">주문 가격</label>
                <div className="trade-number">
                  <input id="trade-price" type="text" inputMode="decimal" value={price} onChange={(event) => update(() => setPrice(event.target.value))} />
                  <span aria-hidden="true">{market.quoteAssetId}</span>
                </div>
              </div>
            )}
            {marketBuy ? (
              <div className="trade-field">
                <label htmlFor="trade-budget">주문 예산</label>
                <div className="trade-number">
                  <input id="trade-budget" type="text" inputMode="decimal" value={budget} onChange={(event) => update(() => setBudget(event.target.value))} />
                  <span aria-hidden="true">{market.quoteAssetId}</span>
                </div>
              </div>
            ) : (
              <div className="trade-field">
                <label htmlFor="trade-quantity">주문 수량</label>
                <div className="trade-number">
                  <input id="trade-quantity" type="text" inputMode="decimal" value={quantity} onChange={(event) => update(() => setQuantity(event.target.value))} />
                  <span aria-hidden="true">{market.baseAssetId}</span>
                </div>
              </div>
            )}
            {goodTillDate && (
              <label className="trade-field" htmlFor="trade-expiry">
                <span>만료 시각</span>
                <input id="trade-expiry" type="datetime-local" value={expiry} onChange={(event) => update(() => setExpiry(event.target.value))} />
              </label>
            )}
          </div>
          {marketBuy && <p className="trade-form-note">예산은 수수료를 포함한 최대 사용 금액입니다.</p>}
          {error && <p className="trade-form-error" role="alert">{error}</p>}
          <button className={side === "BUY" ? "trade-submit trade-buy" : "trade-submit trade-sell"} type="submit">
            {side === "BUY" ? "매수 주문" : "매도 주문"}
          </button>
        </fieldset>
      </form>
      {commandStatus}
    </section>
  );
}
