import type { Market } from "./market-catalog";

export const intervals = {
  "1m": "1분",
  "5m": "5분",
  "15m": "15분",
  "1h": "1시간",
  "1d": "일",
  "1w": "주",
  "1mo": "월",
  "1y": "연",
} as const;

export type Interval = keyof typeof intervals;

export const priceText = (value: string | bigint, scale: number) => formatFixed(value, scale, 2);
export const quantityText = (value: string | bigint, scale: number) => formatFixed(value, scale, 3);
export const unitText = (value: string | bigint, scale: number) => formatFixed(value, scale, 0);

function formatFixed(value: string | bigint, scale: number, minimumDecimals: number) {
  const text = value.toString();
  const negative = text.startsWith("-");
  const digits = (negative ? text.slice(1) : text).padStart(scale + 1, "0");
  const decimalAt = digits.length - scale;
  const whole = digits.slice(0, decimalAt).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  const fraction = digits.slice(decimalAt).replace(/0+$/, "").padEnd(Math.min(scale, minimumDecimals), "0");
  return (negative ? "−" : "") + whole + (fraction ? "." + fraction : "");
}

export function assetAmountText(value: string, assetId: string, market: Market) {
  const formatted = assetId === market.baseAssetId ? quantityText(value, market.baseAssetScale)
    : assetId === market.quoteAssetId ? priceText(value, market.quoteAssetScale)
    : value;
  return formatted + " " + assetId;
}
