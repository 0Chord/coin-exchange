import "pretendard/dist/web/variable/pretendardvariable-dynamic-subset.css";
import "./styles.css";
import { createChart } from "./chart";
import { intervals, priceText, quantityText, type Interval } from "./format";
import { connectMarketData, type Level, type MarketState, type Reading } from "./market-data";

const required = <T extends Element = HTMLElement>(selector: string) => document.querySelector<T>(selector)!;
const terminal = required(".terminal");
const periods = required("#periods");
const updateChart = createChart(required<SVGSVGElement>("#chart-plot"), required("#chart-area"), required("#chart-readout"));
const chartStatus = required("#chart-status");
const bookStatus = required("#book-status");
const emptyChart = required("#empty-chart");
const emptyBook = required("#empty-book");
const bookTable = required(".book-table");
const lastPrice = required("#last-price");
const marketPrice = required(".market-price");
const settledAt = required("#settled-at");
const bestBid = required("#best-bid");
const bestAsk = required("#best-ask");
const asks = required("#asks");
const bids = required("#bids");
const spread = required("#spread");
const depthButtons = Array.from(document.querySelectorAll<HTMLButtonElement>("[data-depth]"));
const settlesAtFormat = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "UTC",
  hourCycle: "h23",
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
});

let latestState: MarketState;
let displayedBook: MarketState["book"]["data"];
let depth = 5;

const periodButtons = Object.entries(intervals).map(([interval, label]) => {
  const button = document.createElement("button");
  button.type = "button";
  button.textContent = label;
  button.addEventListener("click", () => market.selectInterval(interval as Interval));
  button.dataset.interval = interval;
  periods.append(button);
  return button;
});

function statusText(reading: Reading<unknown>) {
  switch (reading.status) {
    case "ready": return "갱신 정상";
    case "lagging": return "반영 지연";
    case "reconnecting": return "다시 연결 중";
    case "unavailable": return "조회 불가";
    case "inconsistent": return "데이터 확인 중";
    case "notReady": return "준비 중";
  }
}

function renderStatus(label: HTMLElement, reading: Reading<unknown>) {
  const text = statusText(reading);
  if (label.textContent !== text) label.textContent = text;
  label.dataset.status = reading.status;
}

function sum(levels: Level[]) {
  return levels.reduce((quantity, level) => quantity + BigInt(level.quantity), 0n);
}

function breakAtSeparators(text: string) {
  return text.replaceAll(",", ",<wbr>").replace(".", "<wbr>.");
}

function renderNumber(element: HTMLElement, text: string) {
  if (element.textContent !== text) element.innerHTML = breakAtSeparators(text);
}

function bookRows(levels: Level[], side: "ask" | "bid", maximum: bigint, count: number) {
  let cumulative = 0n;
  const rows: string[] = [];
  for (const level of levels) {
    cumulative += BigInt(level.quantity);
    const percent = Number(cumulative * 1000n / maximum) / 10;
    rows.push(`<tr class="level ${side}" style="--depth: ${percent}%">
      <td>${breakAtSeparators(priceText(level.price))}</td>
      <td>${breakAtSeparators(quantityText(level.quantity))}</td>
      <td>${breakAtSeparators(quantityText(cumulative))}</td>
    </tr>`);
  }
  if (side === "ask") rows.reverse();
  const placeholders = '<tr class="level placeholder"><td>—</td><td>—</td><td>—</td></tr>'.repeat(count - rows.length);
  return side === "ask" ? placeholders + rows.join("") : rows.join("") + placeholders;
}

function renderBook(data: MarketState["book"]["data"]) {
  const askLevels = data?.asks.slice(0, depth) ?? [];
  const bidLevels = data?.bids.slice(0, depth) ?? [];
  const askTotal = sum(askLevels);
  const bidTotal = sum(bidLevels);
  const maximum = (askTotal > bidTotal ? askTotal : bidTotal) || 1n;
  asks.innerHTML = bookRows(askLevels, "ask", maximum, depth);
  bids.innerHTML = bookRows(bidLevels, "bid", maximum, depth);
  const ask = askLevels[0];
  const bid = bidLevels[0];
  renderNumber(bestAsk, ask ? priceText(ask.price) : "—");
  renderNumber(bestBid, bid ? priceText(bid.price) : "—");
  renderNumber(spread, ask && bid ? priceText(BigInt(ask.price) - BigInt(bid.price)) : "—");
}

function render(state: MarketState) {
  latestState = state;
  for (const button of periodButtons) {
    button.setAttribute("aria-pressed", String(button.dataset.interval === state.interval));
  }
  terminal.dataset.bookStatus = state.book.status;
  renderStatus(chartStatus, state.candles);
  renderStatus(bookStatus, state.book);
  updateChart(state.candles.data, state.interval);
  emptyChart.hidden = Boolean(state.candles.data?.values.length);
  emptyChart.textContent = state.candles.status === "ready" ? "이 구간의 체결 내역이 없습니다." : statusText(state.candles);
  const noLevels = state.book.status === "ready" && state.book.data?.asks.length === 0 && state.book.data.bids.length === 0;
  emptyBook.hidden = !noLevels;
  bookTable.hidden = noLevels;
  const trade = state.trade.data;
  const lastPriceText = trade ? priceText(trade.price) : "—";
  marketPrice.dataset.wide = String(lastPriceText.length > 14);
  renderNumber(lastPrice, lastPriceText);
  settledAt.textContent = trade ? settlesAtFormat.format(trade.settledAt) + " UTC" : "—";
  if (displayedBook !== state.book.data) {
    displayedBook = state.book.data;
    renderBook(displayedBook);
  }
}

for (const button of document.querySelectorAll<HTMLButtonElement>("[data-pane-button]")) {
  button.addEventListener("click", () => {
    terminal.dataset.pane = button.dataset.paneButton;
    for (const other of document.querySelectorAll("[data-pane-button]")) {
      other.setAttribute("aria-pressed", String(other === button));
    }
  });
}

for (const button of depthButtons) {
  button.addEventListener("click", () => {
    depth = Number(button.dataset.depth);
    for (const other of depthButtons) other.setAttribute("aria-pressed", String(other === button));
    renderBook(latestState.book.data);
  });
}

renderBook(undefined);
const market = connectMarketData(render);
window.addEventListener("pagehide", ({ persisted }) => {
  if (!persisted) market.close();
});
