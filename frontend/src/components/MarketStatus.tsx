import type { Reading } from "../market-data";

export function marketStatusText(status: Reading<unknown>["status"]) {
  switch (status) {
    case "ready": return "갱신 정상";
    case "lagging": return "반영 지연";
    case "reconnecting": return "다시 연결 중";
    case "unavailable": return "조회 불가";
    case "inconsistent": return "데이터 확인 중";
    case "notReady": return "준비 중";
  }
}

export function MarketStatus({ id, status }: { id: string; status: Reading<unknown>["status"] }) {
  return <span className="status" id={id} role="status" data-status={status}>{marketStatusText(status)}</span>;
}
