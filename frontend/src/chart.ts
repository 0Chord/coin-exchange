import { intervals, priceText, quantityText, type Interval } from "./format";
import { maxLong, type OrderPolicy } from "./market-catalog";
import type { Candle, CandleSeries } from "./market-data";
import { tickAt } from "./order-policy";

const minute = 60_000;
const fixedIntervals = {
  "1m": minute,
  "5m": 5 * minute,
  "15m": 15 * minute,
  "1h": 60 * minute,
  "1d": 1_440 * minute,
  "1w": 10_080 * minute,
} as const;
const monday = Date.UTC(1970, 0, 5);
const hourMinute = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "UTC",
  hourCycle: "h23",
  hour: "2-digit",
  minute: "2-digit",
});
const monthDay = new Intl.DateTimeFormat("ko-KR", { timeZone: "UTC", month: "numeric", day: "numeric" });

function slot(time: number, interval: Interval) {
  if (interval === "1mo" || interval === "1y") {
    const date = new Date(time);
    const year = date.getUTCFullYear();
    return interval === "1y" ? year : year * 12 + date.getUTCMonth();
  }
  return Math.floor((time - (interval === "1w" ? monday : 0)) / fixedIntervals[interval]);
}

function slotTime(index: number, interval: Interval) {
  if (interval === "1y") return Date.UTC(index, 0);
  if (interval === "1mo") return Date.UTC(Math.floor(index / 12), index % 12);
  return index * fixedIntervals[interval] + (interval === "1w" ? monday : 0);
}

function axisTime(index: number, interval: Interval) {
  const time = slotTime(index, interval);
  if (interval === "1y") return String(index);
  if (interval === "1mo") return new Date(time).toISOString().slice(0, 7);
  if (interval === "1d" || interval === "1w") return monthDay.format(time);
  return hourMinute.format(time);
}

function pointLabel(candle: Candle, interval: Interval, baseAssetScale: number, quoteAssetScale: number) {
  return `<span>${new Date(candle.startedAt).toISOString().slice(0, 10)} ${hourMinute.format(candle.startedAt)} · ${intervals[interval]}봉</span>
    <span>시 <b>${priceText(candle.open, quoteAssetScale)}</b></span>
    <span>고 <b>${priceText(candle.high, quoteAssetScale)}</b></span>
    <span>저 <b>${priceText(candle.low, quoteAssetScale)}</b></span>
    <span>종 <b>${priceText(candle.close, quoteAssetScale)}</b></span>
    <span>거래량 <b>${quantityText(candle.volume, baseAssetScale)}</b></span>`;
}

function ratio(numerator: bigint, denominator: bigint) {
  return Number(numerator * 1_000_000n / denominator) / 1_000_000;
}

function priceTicks(lower: bigint, upper: bigint, policy?: OrderPolicy) {
  const target = (upper - lower + 3n) / 4n;
  const unit = 10n ** BigInt(target.toString().length - 1);
  const grid = [unit, 2n * unit, 5n * unit, 10n * unit].find((candidate) => candidate >= target)!;
  const tick = policy ? tickAt(policy, upper) : 1n;
  const step = (grid + tick - 1n) / tick * tick;
  const values: bigint[] = [];
  for (let value = (lower + step - 1n) / step * step; value <= upper; value += step) {
    if (policy && (value < policy.priceBands[0].fromInclusive || value > maxLong)) continue;
    values.push(value);
  }
  return values;
}

export function createChart(
  plot: SVGSVGElement,
  area: HTMLElement,
  readout: HTMLElement,
  baseAssetScale: number,
  quoteAssetScale: number,
  policy?: OrderPolicy,
) {
  let series: CandleSeries | undefined;
  let interval: Interval = "1m";
  let receivedAt = Date.now();
  let selectedTime: number | undefined;
  let points: { x: number; candle: Candle }[] = [];

  function draw() {
    const { width, height } = area.getBoundingClientRect();
    if (!width || !height) return;
    const candles = series?.values ?? [];
    const latest = candles.at(-1);
    plot.setAttribute("viewBox", `0 0 ${width} ${height}`);
    if (!series || !latest) {
      plot.replaceChildren();
      readout.replaceChildren();
      points = [];
      return;
    }

    const high = candles.reduce((value, item) => BigInt(item.high) > value ? BigInt(item.high) : value, 0n);
    const low = candles.reduce((value, item) => BigInt(item.low) < value ? BigInt(item.low) : value, high);
    const volume = candles.reduce((value, item) => BigInt(item.volume) > value ? BigInt(item.volume) : value, 1n);
    const tick = policy ? tickAt(policy, high) : 1n;
    const margin = (high - low) / 12n;
    const padding = margin > tick ? margin : tick;
    const upper = high + padding;
    const lower = low > padding ? low - padding : 0n;
    const prices = priceTicks(lower, upper, policy);
    const longestLabel = Math.max(...prices.map((price) => priceText(price, quoteAssetScale).length), priceText(latest.close, quoteAssetScale).length);
    const axisWidth = longestLabel * 6.6 + 12;
    const edge = width - axisWidth;
    const left = 7;
    const top = 15;
    const bottom = height - 31;
    const priceBottom = bottom - 71;
    const volumeHeight = 56;
    const end = series.to !== undefined ? slot(series.to, interval) : slot(receivedAt, interval) + 1;
    const start = series.from !== undefined ? slot(series.from, interval) : end - 60;
    const count = Math.min(60, Math.max(1, end - start));
    const step = (edge - left) / count;
    const x = (index: number) => left + (index + 0.5) * step;
    const y = (value: bigint) => top + ratio(upper - value, upper - lower) * (priceBottom - top);
    const lastY = y(BigInt(latest.close));
    const selected = candles.find((item) => item.startedAt === selectedTime) ?? latest;
    const layers: string[] = [];

    for (const value of prices) {
      const row = y(value);
      layers.push(`<path class="chart-grid" d="M${left} ${row}H${edge}"/>`);
      if (Math.abs(row - lastY) > 13) {
        layers.push(`<text class="axis-text price-tick" x="${edge + 8}" y="${row + 3.5}">${priceText(value, quoteAssetScale)}</text>`);
      }
    }
    const ticks = width < 410 ? [0, 0.5, 1] : [0, 0.25, 0.5, 0.75, 1];
    for (const part of ticks) {
      const index = Math.round((count - 1) * part);
      const position = x(index);
      const anchor = part === 0 ? "start" : part === 1 ? "end" : "middle";
      layers.push(`<path class="chart-grid" d="M${position} ${top}V${bottom}"/>
        <text class="axis-text" x="${position}" y="${height - 12}" text-anchor="${anchor}">${axisTime(start + index, interval)}</text>`);
    }
    layers.push(`<path class="chart-grid" d="M${left} ${bottom}H${edge}M${edge} ${top}V${bottom}"/>`);

    points = [];
    for (const candle of candles) {
      const index = slot(candle.startedAt, interval) - start;
      if (index < 0 || index >= count) continue;
      const center = x(index);
      const open = y(BigInt(candle.open));
      const close = y(BigInt(candle.close));
      const rising = BigInt(candle.close) >= BigInt(candle.open);
      const side = rising ? "rising" : "falling";
      const barWidth = Math.max(2, Math.min(12, step * 0.66));
      const volumeBar = ratio(BigInt(candle.volume), volume) * volumeHeight;
      const wick = `M${center} ${y(BigInt(candle.high))}V${y(BigInt(candle.low))}`;
      layers.push(`<g class="${side}" data-candle>
        <path class="wick" d="${wick}"/>
        <rect x="${center - barWidth / 2}" y="${Math.min(open, close)}" width="${barWidth}" height="${Math.max(1, Math.abs(close - open))}"/>
        <rect class="volume" x="${center - barWidth / 2}" y="${bottom - volumeBar}" width="${barWidth}" height="${volumeBar}"/>
      </g>`);
      points.push({ x: center, candle });
    }

    const selectedPoint = points.find(({ candle }) => candle.startedAt === selectedTime);
    layers.push(`<path class="last-guide" d="M${left} ${lastY}H${edge}"/>`);
    if (selectedPoint) {
      layers.push(`<path class="crosshair" d="M${selectedPoint.x} ${top}V${bottom}"/>`);
    }
    layers.push(`<rect class="last-label-fill" x="${edge + 1}" y="${lastY - 9}" width="${axisWidth - 2}" height="18"/>
      <text class="last-label" x="${edge + 8}" y="${lastY + 3.5}">${priceText(latest.close, quoteAssetScale)}</text>`);

    plot.innerHTML = layers.join("");
    readout.innerHTML = pointLabel(selected, interval, baseAssetScale, quoteAssetScale);
  }

  function movePointer(event: PointerEvent) {
    const position = event.clientX - plot.getBoundingClientRect().left;
    const nearest = points.reduce<{ x: number; candle: Candle } | undefined>((best, candidate) =>
      !best || Math.abs(candidate.x - position) < Math.abs(best.x - position) ? candidate : best, undefined);
    if (nearest?.candle.startedAt === selectedTime) return;
    selectedTime = nearest?.candle.startedAt;
    draw();
  }

  function leavePlot() {
    selectedTime = undefined;
    draw();
  }

  const observer = new ResizeObserver(draw);
  observer.observe(area);
  plot.addEventListener("pointermove", movePointer);
  plot.addEventListener("pointerleave", leavePlot);

  return {
    update(next: CandleSeries | undefined, nextInterval: Interval) {
      if (series === next && interval === nextInterval) return;
      if (interval !== nextInterval) selectedTime = undefined;
      series = next;
      interval = nextInterval;
      receivedAt = Date.now();
      draw();
    },
    dispose() {
      observer.disconnect();
      plot.removeEventListener("pointermove", movePointer);
      plot.removeEventListener("pointerleave", leavePlot);
    },
  };
}
