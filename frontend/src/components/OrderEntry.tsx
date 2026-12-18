import { useState, type FormEvent, type ReactNode } from "react";
import { priceText, quantityText, unitText } from "../format";
import { maxLong, type Market, type OrderPolicy } from "../market-catalog";
import { limitPreview } from "../order-policy";
import { parseTradingAmount, type OrderInput, type TradeBalance, type TradeReading } from "../trading-client";
import { PriceText } from "./PriceText";

type Props = {
  market: Market;
  access?: ReactNode;
  balances: ReadonlyMap<string, TradeReading<TradeBalance>>;
  disabled: boolean;
  commandStatus: ReactNode;
  onOrder: (input: OrderInput) => void;
};

export function OrderEntry({ market, access, balances, disabled, commandStatus, onOrder }: Props) {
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
  const { rules, baseAssetScale, quoteAssetScale } = market;
  const entryStep = rules?.entryStep ?? market.quantityStep;
  const selected = rules?.limits.find((item) => item.orderType === orderType && item.side === side);
  const allowed = !rules || selected?.allowed.includes(limit ? timeInForce : "IOC");
  const orderPolicy: OrderPolicy | undefined = rules ? {
    id: "PUBLISHED", priceBands: rules.priceBands,
    minimumAmount: selected?.minimumAmount ?? 1n, maximumAmount: selected?.maximumAmount ?? maxLong,
  } : market.orderPolicy;
  const quote = (value: bigint) => unitText(value, quoteAssetScale) + " " + market.quoteAssetId;
  const base = (value: bigint | string) => unitText(value, baseAssetScale) + " " + market.baseAssetId;
  const priceAtoms = limit ? parseTradingAmount(price, quoteAssetScale) : undefined;
  const quantityAtoms = marketBuy ? undefined : parseTradingAmount(quantity, baseAssetScale);
  const budgetAtoms = marketBuy ? parseTradingAmount(budget, quoteAssetScale) : undefined;
  const priceValue = BigInt(priceAtoms ?? 0);
  const preview = limit ? limitPreview({ ...market, quantityStep: entryStep, orderPolicy }, priceValue, BigInt(quantityAtoms ?? 0)) : undefined;
  const amounts = preview?.amounts;
  const amount = budgetAtoms ? BigInt(budgetAtoms) : amounts?.total;
  const amountLabel = marketBuy ? "주문 예산" : "주문 금액";
  const amountError = orderPolicy && amount !== undefined && (
    amount < orderPolicy.minimumAmount ? amountLabel + "은 " + quote(orderPolicy.minimumAmount) + " 이상이어야 합니다." :
    amount > orderPolicy.maximumAmount ? amountLabel + "은 " + quote(orderPolicy.maximumAmount) + " 이하여야 합니다." : undefined
  );

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (disabled || !allowed) return;
    const input: OrderInput = { side, orderType, timeInForce: limit ? timeInForce : "IOC" };
    if (limit) {
      input.price = priceAtoms;
      if (!input.price) {
        setError("가격은 소수점 " + market.quoteAssetScale + "자리 이내의 양수여야 합니다.");
        return;
      }
      if (preview && priceValue < preview.minimum) {
        setError("주문 가격은 " + quote(preview.minimum) + " 이상이어야 합니다.");
        return;
      }
      if (priceValue % (preview?.tick ?? BigInt(market.priceTick)) !== 0n) {
        setError(preview ? "이 가격대의 호가 간격은 " + quote(preview.tick) + "입니다." : "마켓의 호가 간격에 맞춰 가격을 입력하세요.");
        return;
      }
    }
    if (marketBuy) {
      input.quoteBudget = budgetAtoms;
      if (!input.quoteBudget) {
        setError("예산은 소수점 " + market.quoteAssetScale + "자리 이내의 양수여야 합니다.");
        return;
      }
    } else {
      input.quantity = quantityAtoms;
      if (!input.quantity) {
        setError(baseAssetScale === 0 ? "수량은 양의 정수여야 합니다." : "수량은 소수점 " + baseAssetScale + "자리 이내의 양수여야 합니다.");
        return;
      }
      if (BigInt(input.quantity) % BigInt(entryStep) !== 0n) {
        setError("마켓의 수량 간격에 맞춰 입력하세요.");
        return;
      }
    }
    if (amountError) {
      setError(amountError);
      return;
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

  function movePrice(next?: bigint) {
    if (next !== undefined) update(() => setPrice(unitText(next, quoteAssetScale).replaceAll(",", "")));
  }

  return (
    <section className="trade-entry" aria-labelledby="trade-entry-heading">
      <h2 id="trade-entry-heading" className="trade-heading">주문 입력</h2>
      {access}
      <div className="trade-balances" aria-label="자산 잔고">
        {[
          { asset: market.baseAssetId, scale: market.baseAssetScale },
          { asset: market.quoteAssetId, scale: market.quoteAssetScale },
        ].map(({ asset, scale }) => {
          const reading = balances.get(asset) ?? { status: "waiting" };
          const format = (value: string) => orderPolicy ? unitText(value, scale)
            : asset === market.baseAssetId ? quantityText(value, scale) : priceText(value, scale);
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
                  <input id="trade-price" type="text" inputMode="decimal" value={price}
                    aria-describedby={preview ? "trade-price-guide" : undefined}
                    onChange={(event) => update(() => setPrice(event.target.value))} />
                  <span aria-hidden="true">{market.quoteAssetId}</span>
                </div>
              </div>
            )}
            {preview && (
              <div className="trade-steps">
                <span id="trade-price-guide">
                  {priceValue < preview.minimum ? "최저 가격 " + quote(preview.minimum) : "호가 간격 " + quote(preview.tick)}
                </span>
                <button type="button" aria-label="한 호가 내리기" disabled={preview.lower === undefined}
                  onClick={() => movePrice(preview.lower)}>−</button>
                <button type="button" aria-label="한 호가 올리기" disabled={preview.higher === undefined || (!priceAtoms && price.trim() !== "")}
                  onClick={() => movePrice(preview.higher)}>+</button>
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
          {!allowed && <p className="trade-form-note">현재 허용되지 않는 주문 조건입니다.</p>}
          {orderPolicy && allowed && (
            <dl className="trade-policy">
              {!marketBuy && <div><dt>수량 단위</dt><dd>{base(entryStep)}</dd></div>}
              {amounts && (amounts.minimum <= amounts.maximum ? (
                <>
                  <div><dt>최소 수량</dt><dd>{base(amounts.minimum)}</dd></div>
                  <div><dt>최대 수량</dt><dd>{base(amounts.maximum)}</dd></div>
                </>
              ) : <div><dt>주문 가능 수량</dt><dd>없음</dd></div>)}
              <div>
                <dt>주문 한도</dt>
                <dd>{rules && !selected?.minimumAmount ? "무제한" :
                  unitText(orderPolicy.minimumAmount, quoteAssetScale) + " ~ " + quote(orderPolicy.maximumAmount)}</dd>
              </div>
              {limit && (
                <div className="trade-total" data-out-of-range={Boolean(amountError)}>
                  <dt>주문 금액 <small>(수수료 제외)</small></dt>
                  <dd>{amount === undefined ? "—" : quote(amount)}</dd>
                </div>
              )}
            </dl>
          )}
          {!limit && rules?.marketOrderProtectionBps !== undefined &&
            <p className="trade-form-note">최우선 호가 기준 보호 폭 {rules.marketOrderProtectionBps}bp</p>}
          {marketBuy && <p className="trade-form-note">예산은 수수료를 포함한 최대 사용 금액입니다.</p>}
          {orderPolicy && !limit && !marketBuy && (
            <p className="trade-form-note">매칭 시작 시 최우선 매수 호가와 주문 수량으로 금액을 확인합니다. 한도를 벗어나면 체결 없이 수량 전부를 반환합니다.</p>
          )}
          {error && <p className="trade-form-error" role="alert">{error}</p>}
          <button disabled={!allowed} className={side === "BUY" ? "trade-submit trade-buy" : "trade-submit trade-sell"} type="submit">
            {side === "BUY" ? "매수 주문" : "매도 주문"}
          </button>
        </fieldset>
      </form>
      {commandStatus}
    </section>
  );
}
