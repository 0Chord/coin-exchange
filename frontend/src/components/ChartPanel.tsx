import { useLayoutEffect, useRef } from "react";
import { createChart } from "../chart";
import { intervals, type Interval } from "../format";
import { marketLabel, type Market } from "../market-catalog";
import type { CandleSeries, Reading } from "../market-data";
import { MarketStatus, marketStatusText } from "./MarketStatus";

type ChartPanelProps = {
  market: Market;
  reading: Reading<CandleSeries>;
  interval: Interval;
  onIntervalChange: (interval: Interval) => void;
  idPrefix?: string;
};

const chartIntervals = Object.keys(intervals) as Interval[];

export function ChartPanel({ market, reading, interval, onIntervalChange, idPrefix = "" }: ChartPanelProps) {
  const area = useRef<HTMLDivElement>(null);
  const plot = useRef<SVGSVGElement>(null);
  const readout = useRef<HTMLDivElement>(null);
  const chart = useRef<ReturnType<typeof createChart> | null>(null);
  const { data, status } = reading;
  const { baseAssetScale, quoteAssetScale, orderPolicy } = market;
  const prefix = idPrefix ? idPrefix + "-" : "";

  useLayoutEffect(() => {
    if (!plot.current || !area.current || !readout.current) return;
    const renderer = createChart(plot.current, area.current, readout.current, baseAssetScale, quoteAssetScale, orderPolicy);
    chart.current = renderer;
    return () => {
      renderer.dispose();
      chart.current = null;
    };
  }, [baseAssetScale, quoteAssetScale, orderPolicy]);

  useLayoutEffect(() => {
    chart.current?.update(data, interval);
  }, [data, interval, baseAssetScale, quoteAssetScale, orderPolicy]);

  return (
    <section className="chart" id={prefix + "chart-panel"} aria-labelledby={prefix + "chart-title"}>
      <div className="panel-heading">
        <h2 id={prefix + "chart-title"}>차트</h2>
        <MarketStatus id={prefix + "chart-status"} status={status} />
      </div>
      <div className="periods" id={prefix + "periods"} role="group" aria-label="봉 주기">
        {chartIntervals.map((period) => (
          <button
            key={period}
            type="button"
            data-interval={period}
            aria-pressed={period === interval}
            onClick={() => onIntervalChange(period)}
          >
            {intervals[period]}
          </button>
        ))}
      </div>
      <div className="chart-readout" id={prefix + "chart-readout"} ref={readout} />
      <div className="chart-area" id={prefix + "chart-area"} ref={area}>
        <svg
          className="chart-plot"
          id={prefix + "chart-plot"}
          role="img"
          aria-label={marketLabel(market) + " 시가, 고가, 저가, 종가 및 거래량 차트"}
          ref={plot}
        />
        <p className="empty-chart" id={prefix + "empty-chart"} hidden={Boolean(data?.values.length)}>
          {status === "ready" ? "이 구간의 체결 내역이 없습니다." : marketStatusText(status)}
        </p>
      </div>
    </section>
  );
}
