import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { assetAmountText } from "../format";
import { marketLabel, type Market, type MarketCatalog } from "../market-catalog";
import {
  createTradingClient, type OrderReference, type OrderTerms, type TradeBalance, type TradeCommandResult,
  type TradeOrder, type TradeReading, type TradingClient,
} from "../trading-client";
import "../trading.css";
import { OrderEntry } from "./OrderEntry";
import { PriceText } from "./PriceText";
import { keepPrevious, orderStateLabel, TradingOrderDetail } from "./TradingOrderDetail";

type OrderPage = NonNullable<Awaited<ReturnType<TradingClient["orders"]>>["data"]>;
type Selection = OrderReference & { admissionSequence?: string };
type Intent = "order" | "cancel";

const activeOrderStates = new Set(["MATCHING_PENDING", "RESTING", "PARTIALLY_FILLED"]);
const historicalOrdersPerPoll = 4;

const commandErrorLabel: Record<string, string> = {
  INSUFFICIENT_BALANCE: "주문에 필요한 잔고가 부족합니다.",
  ORDER_AMOUNT_OUT_OF_RANGE: "주문 금액이 마켓의 허용 범위를 벗어났습니다.",
  UNREPRESENTABLE_RESERVATION: "호가 간격과 수량 단위, 주문 금액을 확인하세요.",
  MARKET_PREPARING: "마켓 거래를 준비하고 있습니다. 거래가 시작되면 다시 주문해 주세요.",
  POLICY_CHANGED: "주문 조건이 바뀌었습니다. 새 조건을 확인하고 다시 주문해 주세요.",
  EXECUTION_CONTEXT_MISMATCH: "마켓 설정이 바뀌었습니다. 다시 확인한 뒤 주문해 주세요.",
  INVALID_INPUT: "주문 입력값을 확인하세요.",
  INVALID_REQUEST: "주문 조건과 입력값을 확인하세요.",
  MISSING_SESSION: "기존 주문 세션을 찾을 수 없습니다. 주문을 시작한 브라우저에서 다시 시도하세요.",
  SESSION_UNAVAILABLE: "주문 세션을 사용할 수 없습니다.",
  COMMAND_IN_PROGRESS: "다른 탭에서 처리 중인 요청이 있습니다.",
  NO_PENDING_COMMAND: "다시 보낼 요청이 없습니다.",
  SEQUENCE_EXHAUSTED: "이 주문 세션의 요청 한도에 도달했습니다.",
};

function mergeOrders(newer: TradeOrder[], older: TradeOrder[]) {
  const known = new Set(newer.map((order) => order.orderId));
  return [...newer, ...older.filter((order) => !known.has(order.orderId))];
}

function commandText({ status, code }: TradeCommandResult, intent: Intent) {
  if (status === "accepted") return intent === "order" ? "주문 접수" : "취소 접수";
  if (status === "pending") {
    return (intent === "cancel" ? "취소" : "주문") + " 접수 결과를 받지 못했습니다.";
  }
  return commandErrorLabel[code] ?? (status === "rejected" ? "요청이 거절됐습니다." : "요청을 보낼 수 없습니다.") + " (" + code + ")";
}

type Props = {
  userId: string;
  market?: Market;
  catalog?: MarketCatalog;
  catalogReady: boolean;
  refreshCatalog: () => void;
  children: ReactNode;
};

export function TradingPanel(props: Props) {
  const [token, setToken] = useState("");
  const [challenged, setChallenged] = useState(false);
  const requireAuthentication = useCallback(() => {
    setChallenged(true);
    setToken("");
  }, []);
  const authRequired = challenged || !!props.market?.rules;
  const access = token ? "authenticated" : authRequired ? "locked" : props.catalog ? "legacy" : "waiting";
  return <TradingSession key={access} {...props} token={token} setToken={setToken}
    authRequired={authRequired} requireAuthentication={requireAuthentication} />;
}

function TradingSession({
  userId, market, catalog, catalogReady, refreshCatalog, children, token, setToken, authRequired, requireAuthentication,
}: Props & { token: string; setToken: (token: string) => void; authRequired: boolean; requireAuthentication: () => void }) {
  const client = useMemo(() => createTradingClient(userId, token || undefined), [userId, token]);
  const [quoted, setQuoted] = useState<OrderTerms>();
  const marketId = market?.marketId;
  const [pending, setPending] = useState(() => client.pending());
  const managed = authRequired || Boolean(pending?.authenticated) || !!token;
  const canQueryAccount = !!catalog && (!managed || !!token);
  const terms = quoted && quoted.marketId === marketId && quoted.configurationVersion === catalog?.configurationVersion &&
    quoted.marketRevision === market?.rules?.marketRevision ? quoted : undefined;
  const [latest, setLatest] = useState<TradeReading<OrderPage>>({ status: "waiting" });
  const [history, setHistory] = useState<OrderPage>();
  const [historyError, setHistoryError] = useState(false);
  const [loadingHistory, setLoadingHistory] = useState(false);
  const [balances, setBalances] = useState(() => new Map<string, TradeReading<TradeBalance>>());
  const baseAssetId = market?.baseAssetId;
  const quoteAssetId = market?.quoteAssetId;
  const [selected, setSelected] = useState<Selection | undefined>(() => {
    const pending = client.pending();
    return pending?.orderId ? { marketId: pending.marketId, orderId: pending.orderId } : client.lastOrder();
  });
  const [command, setCommand] = useState<{ intent: Intent; orderId?: string; result?: TradeCommandResult }>();
  const [sending, setSending] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const [requestedCancellations, setRequestedCancellations] = useState(() => {
    const receipt = client.lastOrder();
    return new Set(receipt?.cancelId ? [receipt.orderId] : []);
  });
  const sendingRef = useRef(false);
  const historyRequest = useRef<AbortController | undefined>(undefined);
  const historyRows = useRef<TradeOrder[]>([]);
  const lastRefreshedOrderId = useRef<string | undefined>(undefined);

  useEffect(() => {
    if (!marketId || !market?.rules || !token) return;
    const controller = new AbortController();
    void client.terms(marketId, controller.signal).then((next) => {
      if (controller.signal.aborted) return;
      setQuoted(next);
    });
    return () => controller.abort();
  }, [client, managed, marketId, token, catalog, refresh]);

  useEffect(() => {
    historyRows.current = history?.orders ?? [];
  }, [history]);

  useEffect(() => {
    if (!canQueryAccount) return;
    const controller = new AbortController();
    const { signal } = controller;
    let timer: number | undefined;
    let newestIds = new Set<string>();
    let refreshingOlder = false;
    async function refreshOlderOrders() {
      const rows = historyRows.current;
      const start = rows.findIndex((order) => order.orderId === lastRefreshedOrderId.current) + 1;
      const candidates = [...rows.slice(start), ...rows.slice(0, start)]
        .filter((order) => !newestIds.has(order.orderId) &&
          (activeOrderStates.has(order.state) || order.financialStatus === "PENDING"))
        .slice(0, historicalOrdersPerPoll);
      if (candidates.length === 0) return;

      const results = await Promise.all(candidates.map((order) => client.order(order, order.admissionSequence, signal)));
      if (signal.aborted) return;
      lastRefreshedOrderId.current = candidates.at(-1)?.orderId;
      const updatedOrders = new Map<string, TradeOrder>();
      for (const { data } of results) {
        if (data && !newestIds.has(data.orderId)) updatedOrders.set(data.orderId, data);
      }
      if (updatedOrders.size > 0) {
        setHistory((current) => current && { ...current, orders: current.orders.map((order) => updatedOrders.get(order.orderId) ?? order) });
      }
    }
    async function poll() {
      const assets = baseAssetId && quoteAssetId ? [baseAssetId, quoteAssetId] : [];
      const [orders, balanceResults] = await Promise.all([
        client.orders(undefined, signal),
        Promise.all(assets.map(async (asset) => ({ asset, reading: await client.balance(asset, signal) }))),
      ]);
      if (signal.aborted) return;
      if (orders.authRequired || balanceResults.some(({ reading }) => reading.authRequired)) {
        requireAuthentication();
        return;
      }
      setLatest((current) => keepPrevious(current, orders));
      if (balanceResults.length) {
        setBalances((current) => {
          const updated = new Map(current);
          for (const { asset, reading } of balanceResults) {
            updated.set(asset, keepPrevious(current.get(asset) ?? { status: "waiting" }, reading));
          }
          return updated;
        });
      }
      if (orders.data) {
        const newestOrders = orders.data.orders;
        newestIds = new Set(newestOrders.map((order) => order.orderId));
        setHistory((current) => current && { ...current, orders: mergeOrders(newestOrders, current.orders) });
        if (historyRows.current.length > 0 && !refreshingOlder) {
          refreshingOlder = true;
          void refreshOlderOrders().finally(() => { refreshingOlder = false; });
        }
      }
      timer = window.setTimeout(poll, 1_500);
    }
    function syncPending() {
      const receipt = client.lastOrder();
      setPending(client.pending());
      if (receipt?.cancelId) setRequestedCancellations((current) => new Set(current).add(receipt.orderId));
    }
    void poll();
    window.addEventListener("storage", syncPending);
    return () => {
      controller.abort();
      window.clearTimeout(timer);
      window.removeEventListener("storage", syncPending);
    };
  }, [client, refresh, baseAssetId, quoteAssetId, canQueryAccount, requireAuthentication]);

  useEffect(() => () => historyRequest.current?.abort(), [client]);

  async function loadMore() {
    const before = history ? history.nextCursor : latest.data?.nextCursor;
    if (!before || historyRequest.current) return;
    const controller = new AbortController();
    historyRequest.current = controller;
    setLoadingHistory(true);
    setHistoryError(false);
    // Freeze the orders already shown before following their cursor.
    setHistory((current) => current ?? latest.data);
    try {
      const page = await client.orders(before, controller.signal);
      if (controller.signal.aborted) return;
      if (page.data) {
        const older = page.data;
        setHistory((current) => ({
          ...older,
          orders: mergeOrders(current?.orders ?? [], older.orders),
        }));
      } else {
        setHistoryError(true);
      }
    } finally {
      if (!controller.signal.aborted) setLoadingHistory(false);
      historyRequest.current = undefined;
    }
  }

  async function send(intent: Intent, execute: () => Promise<TradeCommandResult>, orderId?: string) {
    if (sendingRef.current) return;
    sendingRef.current = true;
    setSending(true);
    setCommand({ intent, orderId });
    try {
      const result = await execute();
      setPending(client.pending());
      setCommand({ intent, orderId, result });
      if (result.code === "EXECUTION_CONTEXT_MISMATCH" || result.code === "POLICY_CHANGED" || result.code === "MARKET_PREPARING") {
        setQuoted(undefined);
        refreshCatalog();
      }
      if (result.status === "accepted" && result.orderId && result.marketId) {
        const { marketId, orderId } = result;
        setSelected((current) => ({
          marketId,
          orderId,
          admissionSequence: result.admissionSequence ??
            (current?.orderId === orderId ? current.admissionSequence : undefined),
        }));
        if (intent === "cancel") setRequestedCancellations((current) => new Set(current).add(orderId));
        setRefresh((version) => version + 1);
      }
    } finally {
      sendingRef.current = false;
      setSending(false);
    }
  }

  const rows = history?.orders ?? latest.data?.orders ?? [];
  const canLoadMore = history ? history.nextCursor !== undefined : latest.data?.nextCursor !== undefined;
  const configurationVersion = catalogReady ? catalog?.configurationVersion : undefined;
  const selectedMarket = catalog?.markets.find(({ marketId }) => marketId === selected?.marketId);
  const actionsDisabled = sending || pending !== undefined || !canQueryAccount;
  const canOrder = canQueryAccount &&
    (!market?.rules || (market.rules.status === "OPEN" && market.rules.assetsEnabled && !!terms));
  const access = managed && (
    <div className="trade-access">
      {!token ? (
        <form onSubmit={(event) => {
          event.preventDefault();
          const credential = new FormData(event.currentTarget).get("token")?.toString().trim();
          if (credential) setToken(credential);
        }}>
          <label>거래 인증 토큰<input name="token" type="password" autoComplete="off" required /></label>
          <button className="trade-secondary" type="submit">거래 조건 조회</button>
        </form>
      ) : (
        <>
          <div className="trade-access-actions">
            <button className="trade-secondary" type="button" disabled={sending} onClick={refreshCatalog}>조건 갱신</button>
            <button className="trade-secondary" type="button" disabled={sending} onClick={() => {
              setToken("");
              setQuoted(undefined);
            }}>인증 해제</button>
          </div>
          {terms && (
            <dl className="trade-policy">
              <div><dt>적용 등급</dt><dd>{terms.tierId}</dd></div>
              <div><dt>메이커 수수료</dt><dd>{terms.makerFeePpm} ppm</dd></div>
              <div><dt>테이커 수수료</dt><dd>{terms.takerFeePpm} ppm</dd></div>
            </dl>
          )}
        </>
      )}
      {!canOrder && <p className="trade-form-note" role="status">
        {market?.rules && (market.rules.status !== "OPEN" || !market.rules.assetsEnabled)
          ? "신규 주문이 중지된 마켓입니다." : token ? "인증과 최신 주문 조건을 확인해 주세요." : "거래 조건을 확인한 후 주문할 수 있습니다."}
      </p>}
    </div>
  );
  const intent = pending?.kind ?? command?.intent;
  const targetOrder = pending ? pending.orderId : command?.orderId;
  const cancelInDetail = intent === "cancel" && targetOrder !== undefined && targetOrder === selected?.orderId;
  const result = command?.intent === intent && command?.orderId === targetOrder ? command?.result : undefined;
  let statusText = "";
  if (sending) statusText = intent === "cancel" ? "취소 요청을 보내는 중" : "주문 요청을 보내는 중";
  else if (result && intent) statusText = commandText(result, intent);
  else if (pending) statusText = pending.kind === "cancel" ? "취소 접수 결과를 확인해야 합니다." : "주문 접수 결과를 확인해야 합니다.";

  const commandStatus = (!managed || token) && (statusText || pending) && (
    <div className="trade-command">
      <p className="trade-command-status" role="status">{statusText}</p>
      {pending && (
        <button className="trade-secondary" type="button" disabled={sending}
          onClick={() => void send(pending.kind, client.retry, pending.orderId)}>
          같은 요청 다시 보내기
        </button>
      )}
    </div>
  );
  const showStatusInEntry = !cancelInDetail && (intent !== "cancel" || Boolean(pending) || sending);

  return (
    <section className="trading-workspace" id="trading-panel" aria-label={market ? marketLabel(market) + " 거래" : "거래"}>
      {children}
      {market ? (
        <OrderEntry
          key={market.marketId + ":" + catalog?.configurationVersion}
          market={market}
          balances={balances}
          access={access}
          disabled={actionsDisabled || !configurationVersion || !canOrder}
          commandStatus={showStatusInEntry ? commandStatus : undefined}
          onOrder={(input) => {
            if (configurationVersion && canOrder) void send("order", () => client.submit(market.marketId, configurationVersion, input, terms));
          }}
        />
      ) : <div className="trade-entry">{access}{commandStatus}</div>}
      <section className="trade-history" aria-labelledby="trade-history-heading">
        <h2 id="trade-history-heading" className="trade-heading">내 주문</h2>
        <div className="trade-history-content">
          {!canQueryAccount && <p className="trade-note">인증 후 주문 내역을 확인할 수 있습니다.</p>}
          {canQueryAccount && latest.status !== "ready" &&
            <p className="trade-note">{latest.status === "waiting" ? "주문 목록 반영 대기 중" : "주문 목록을 갱신할 수 없습니다."}</p>}
          {latest.status === "ready" && latest.lagging && <p className="trade-note">주문 목록 갱신 대기 중</p>}
          {latest.status === "ready" && rows.length === 0 && <p className="trade-note">주문 내역이 없습니다.</p>}
          {rows.length > 0 && (
            <ul className="trade-order-list">
              {rows.map((order) => {
                const side = order.side === "BUY" ? "매수" : "매도";
                const type = order.orderType === "LIMIT" ? "지정가" : "시장가";
                const state = orderStateLabel[order.state] ?? order.state;
                const amounts: string[] = [];
                const orderMarket = catalog?.markets.find(({ marketId }) => marketId === order.marketId);
                if (orderMarket) {
                  const { baseAssetId: base, quoteAssetId: quote } = orderMarket;
                  if (order.price !== undefined) amounts.push(assetAmountText(order.price, quote, orderMarket));
                  if (order.quoteBudget !== undefined) amounts.push(assetAmountText(order.quoteBudget, quote, orderMarket));
                  if (order.initialQuantity !== undefined) amounts.push(assetAmountText(order.initialQuantity, base, orderMarket));
                }
                return (
                  <li key={order.orderId}>
                    <button
                      type="button"
                      aria-label={["주문 상세", order.orderId, side, type, order.timeInForce, state, ...amounts].join(" ")}
                      aria-pressed={selected?.orderId === order.orderId}
                      onClick={() => setSelected({ marketId: order.marketId, orderId: order.orderId, admissionSequence: order.admissionSequence })}
                    >
                      <span>
                        <strong className={order.side === "BUY" ? "trade-buy" : "trade-sell"}>{side}</strong>
                        {" "}{type}{" "}{order.timeInForce}{" "}{orderMarket ? marketLabel(orderMarket) : order.marketId}
                      </span>
                      <span>{state}</span>
                      <span className="trade-order-amount">
                        {amounts.map((amount) => <span key={amount}><PriceText value={amount} /></span>)}
                      </span>
                    </button>
                  </li>
                );
              })}
            </ul>
          )}
          {historyError && <p className="trade-note" role="status">이전 주문을 불러올 수 없습니다.</p>}
          {canLoadMore && (
            <button className="trade-secondary" type="button" disabled={loadingHistory} onClick={() => void loadMore()}>
              주문 더 보기
            </button>
          )}
          {canQueryAccount && selected?.orderId && (
            <TradingOrderDetail
              key={selected.marketId + ":" + selected.orderId}
              client={client}
              selected={selected}
              market={selectedMarket}
              refresh={refresh}
              actionsDisabled={actionsDisabled || !selectedMarket}
              cancellationRequested={requestedCancellations.has(selected.orderId)}
              cancellationStatus={cancelInDetail ? commandStatus : undefined}
              onCancel={(orderId) => {
                if (catalog) void send("cancel", () => client.cancel(selected, catalog.configurationVersion), orderId);
              }}
            />
          )}
        </div>
      </section>
    </section>
  );
}
