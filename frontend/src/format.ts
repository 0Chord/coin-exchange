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

export const priceText = (value: string | bigint) => formatFixed(value, 6, 2);
export const quantityText = (value: string | bigint) => formatFixed(value, 8, 3);

function formatFixed(value: string | bigint, scale: number, minimumDecimals: number) {
  const text = value.toString();
  const negative = text.startsWith("-");
  const digits = (negative ? text.slice(1) : text).padStart(scale + 1, "0");
  const whole = digits.slice(0, -scale).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  const fraction = digits.slice(-scale).replace(/0+$/, "").padEnd(minimumDecimals, "0");
  return (negative ? "−" : "") + whole + "." + fraction;
}
