import { useEffect, useState, type ReactNode } from "react";
import { assetAmountText } from "../format";
import type { Market } from "../market-catalog";
import type { FillCursor, OrderReference, TradeFee, TradeOrder, TradeReading, TradingClient } from "../trading-client";
import { PriceText } from "./PriceText";

export const orderStateLabel: Record<string, string> = {
  MATCHING_PENDING: "매칭 대기",
  RESTING: "미체결",
  PARTIALLY_FILLED: "부분 체결",
  FILLED: "전량 체결",
  CANCELLED: "취소",
  NOT_EXECUTED: "미체결 종료",
  TERMINATED: "시장가 종료",
  EXPIRED: "만료",
};

const terminationReasonLabel: Record<string, string> = {
  QUANTITY_FILLED: "전량 체결",
  BUDGET_EXHAUSTED: "남은 예산으로 추가 체결 불가",
  NO_LIQUIDITY: "체결 가능한 호가 없음",
  PRICE_PROTECTION: "가격 보호로 종료",
  ORDER_AMOUNT_OUT_OF_RANGE: "주문 금액이 허용 범위를 벗어남",
};

const dateFormatter = new Intl.DateTimeFormat("ko-KR", { dateStyle: "short", timeStyle: "short" });
const pollDelay = 1_500;

type FillPage = NonNullable<Awaited<ReturnType<TradingClient["fills"]>>["data"]>;
type Selection = OrderReference & { admissionSequence?: string };

type Props = {
  client: TradingClient;
  selected: Selection;
  market?: Market;
  refresh: number;
  actionsDisabled: boolean;
  cancellationRequested: boolean;
  cancellationStatus: ReactNode;
  onCancel: (orderId: string) => void;
};

function financialLabel(order: TradeOrder) {
  const applied = order.financialStatus === "APPLIED";
  const remainderFields = ["unusedQuoteBudget", "cancelledQuantity", "notExecutedQuantity"] as const;
  const returnedRemainder = remainderFields.some((field) => BigInt(order[field] ?? "0") > 0n);
  const released = ["CANCELLED", "NOT_EXECUTED", "EXPIRED"].includes(order.state) ||
    (order.state === "TERMINATED" && returnedRemainder);
  if (released) {
    const asset = order.side === "SELL" ? "예약 수량" : "예약금";
    return asset + (applied ? " 반환 완료" : " 반환 대기");
  }
  if (order.state === "MATCHING_PENDING") return "매칭 반영 대기";
  if (order.state === "RESTING") return applied ? "원장 반영 완료" : "원장 반영 대기";
  return applied ? "정산 완료" : "정산 대기";
}

function canCancel(order: TradeOrder) {
  return order.orderType === "LIMIT" && (order.timeInForce === "GTC" || order.timeInForce === "GTD") &&
    (order.state === "RESTING" || order.state === "PARTIALLY_FILLED") &&
    BigInt(order.remainingQuantity ?? "0") > 0n;
}

function feeText(fee: TradeFee, market: Market) {
  return assetAmountText(fee.amount, fee.assetId, market);
}

function detailValues(order: TradeOrder, market: Market): [string, string][] {
  const base = (amount: string) => assetAmountText(amount, market.baseAssetId, market);
  const quote = (amount: string) => assetAmountText(amount, market.quoteAssetId, market);
  const price = order.price !== undefined ? quote(order.price) : "시장가";
  const side = order.side === "BUY" ? "매수" : "매도";
  const type = order.orderType === "LIMIT" ? "지정가" : "시장가";
  const values: [string, string][] = [
    ["주문 방식", side + " " + type + " " + order.timeInForce],
    ["주문 가격", price],
  ];
  if (order.initialQuantity !== undefined) values.push(["주문 수량", base(order.initialQuantity)]);
  if (order.quoteBudget !== undefined) values.push(["주문 예산", quote(order.quoteBudget)]);
  if (order.referencePrice !== undefined) values.push(["매칭 기준가", quote(order.referencePrice)]);
  values.push(["체결 수량", base(order.filledQuantity)]);
  if (order.remainingQuantity !== undefined) values.push(["잔량", base(order.remainingQuantity)]);
  if (order.cancelledQuantity !== "0") values.push(["취소 수량", base(order.cancelledQuantity)]);
  if (order.notExecutedQuantity && order.notExecutedQuantity !== "0") {
    values.push(["미체결 수량", base(order.notExecutedQuantity)]);
  }
  if (order.executedQuoteAmount !== undefined) values.push(["체결 대금", quote(order.executedQuoteAmount)]);
  if (order.releasedAmount !== undefined && order.financialStatus === "APPLIED") {
    values.push(order.side === "BUY" ? ["반환 금액", quote(order.releasedAmount)] : ["반환 수량", base(order.releasedAmount)]);
  }
  if (order.expiresAt) values.push(["만료 시각", dateFormatter.format(new Date(order.expiresAt))]);
  if (order.terminationReason) {
    values.push(["종료 사유", terminationReasonLabel[order.terminationReason] ?? order.terminationReason]);
  }
  return values;
}

export function keepPrevious<T>(current: TradeReading<T>, next: TradeReading<T>): TradeReading<T> {
  return next.status === "waiting" || next.status === "unavailable" ? { ...next, data: current.data } : next;
}

export function TradingOrderDetail({ client, selected, market, refresh, actionsDisabled, cancellationRequested, cancellationStatus, onCancel }: Props) {
  const { marketId, orderId, admissionSequence } = selected;
  const [order, setOrder] = useState<TradeReading<TradeOrder>>({ status: "waiting" });
  const [fills, setFills] = useState<TradeReading<FillPage>>({ status: "waiting" });
  const [fillPages, setFillPages] = useState<FillCursor[]>([]);
  const fillCursor = fillPages.at(-1);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    let timer: number | undefined;
    async function poll() {
      const [latestOrder, latestFills] = await Promise.all([
        client.order({ marketId, orderId }, admissionSequence, signal),
        client.fills({ marketId, orderId }, fillCursor, signal, admissionSequence),
      ]);
      if (signal.aborted) return;
      setOrder((current) => keepPrevious(current, latestOrder));
      setFills((current) => keepPrevious(current, latestFills));
      timer = window.setTimeout(poll, pollDelay);
    }
    void poll();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [client, marketId, orderId, admissionSequence, fillCursor, refresh]);

  function visitFills(pages: FillCursor[]) {
    setFills({ status: "waiting" });
    setFillPages(pages);
  }

  const result = order.data;
  const changedFunds = result && financialLabel(result);
  const orderValues = result && market ? detailValues(result, market) : [];

  const nextFillPage = fills.status === "ready" ? fills.data?.nextCursor : undefined;
  return (
    <section className="trade-detail" aria-labelledby="trade-detail-heading">
      <h3 id="trade-detail-heading">주문 상세</h3>
      <p className="trade-order-id">{orderId}</p>
      {order.status === "waiting" && <p className="trade-note">{result ? "주문 정보 갱신 대기 중" : "주문 반영 대기 중"}</p>}
      {order.status === "ready" && order.lagging && <p className="trade-note">주문 정보 갱신 대기 중</p>}
      {order.status === "unavailable" && <p className="trade-note">{result ? "최근 조회된 주문 정보입니다." : "주문을 조회할 수 없습니다."}</p>}
      {order.status === "missing" && <p className="trade-note">조회된 주문이 없습니다.</p>}
      {result && !market && <p className="trade-note">마켓 정보를 확인하는 중입니다.</p>}
      {result && market && (
        <>
          <div className="trade-detail-state">
            <strong>{orderStateLabel[result.state] ?? result.state}</strong>
            <span className={result.financialStatus === "APPLIED" ? "" : "trade-waiting"}>{changedFunds}</span>
          </div>
          <dl className="trade-order-values">
            {orderValues.map(([label, value]) => (
              <div key={label}><dt>{label}</dt><dd><PriceText value={value} /></dd></div>
            ))}
          </dl>
          {canCancel(result) && (
            <button className="trade-secondary" type="button" disabled={actionsDisabled || cancellationRequested || order.status !== "ready"} onClick={() => onCancel(orderId)}>
              {cancellationRequested ? "잔량 취소 접수됨" : "잔량 취소"}
            </button>
          )}
        </>
      )}
      {cancellationStatus}
      <section className="trade-fills" aria-labelledby="trade-fills-heading">
        <h4 id="trade-fills-heading">체결 내역</h4>
        {market && fills.data?.settledFeeTotal && (
          <div className="trade-fee-total">
            <span>확정 수수료 합계</span>
            <strong><PriceText value={feeText(fills.data.settledFeeTotal, market)} /></strong>
          </div>
        )}
        {(fills.status === "waiting" || fills.status === "unavailable") && (
          <p className="trade-note">{fills.status === "waiting" ? "체결 내역 반영 대기 중" : "체결 내역을 갱신할 수 없습니다."}</p>
        )}
        {fills.status === "ready" && fills.data?.fills.length === 0 && <p className="trade-note">체결 내역이 없습니다.</p>}
        {market && fills.data && fills.data.fills.length > 0 && (
          <ul className="trade-fill-list">
            {fills.data.fills.map((fill) => (
              <li key={fill.tradeId}>
                <div>
                  <span><PriceText value={assetAmountText(fill.price, market.quoteAssetId, market)} /></span>
                  <span><PriceText value={assetAmountText(fill.quantity, market.baseAssetId, market)} /></span>
                </div>
                <div>
                  <span className={fill.settlementStatus === "PENDING" ? "trade-waiting" : ""}>
                    {fill.settlementStatus === "PENDING" ? "정산 대기" : "정산 완료"}
                  </span>
                  {fill.chargedFee &&
                    <span>수수료 <PriceText value={feeText(fill.chargedFee, market)} /></span>}
                </div>
                <small className="trade-fill-id">{fill.tradeId}</small>
              </li>
            ))}
          </ul>
        )}
        {(fillPages.length > 0 || nextFillPage) && (
          <div className="trade-pagination">
            {fillPages.length > 0 && <button className="trade-secondary" type="button" onClick={() => visitFills(fillPages.slice(0, -1))}>이전 체결</button>}
            {nextFillPage && <button className="trade-secondary" type="button" onClick={() => visitFills([...fillPages, nextFillPage])}>체결 더 보기</button>}
          </div>
        )}
      </section>
    </section>
  );
}
