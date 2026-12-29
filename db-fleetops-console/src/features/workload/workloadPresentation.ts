import type { Workload, RuleKind } from "./types";

const integer = new Intl.NumberFormat("ko-KR", { maximumFractionDigits: 0 });
const decimal = new Intl.NumberFormat("ko-KR", {
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});
/** 원본 측정값은 보존하고 화면에서만 단위별로 반올림합니다. */
export function formatMetric(value: unknown, fractional = false): string {
  return typeof value === "number" && Number.isFinite(value)
    ? (fractional ? decimal : integer).format(value)
    : "미기록";
}
export function formatRunTime(value: string): string {
  const date = new Date(value);
  return Number.isNaN(date.getTime())
    ? "시각 미기록"
    : new Intl.DateTimeFormat("ko-KR", {
        year: "numeric",
        month: "2-digit",
        day: "2-digit",
        hour: "2-digit",
        minute: "2-digit",
        second: "2-digit",
        hour12: false,
        timeZone: "Asia/Seoul",
      }).format(date);
}
export const ruleLabels: Record<RuleKind, string> = {
  DEFAULT: "DB 기본값",
  CONSTANT: "고정 값",
  SEQUENCE: "순차 증가",
  INTEGER: "무작위 정수",
  DECIMAL: "무작위 소수",
  CHOICE: "목록에서 선택",
  TEMPLATE: "문자열 템플릿",
  UUID: "UUID",
  DATE: "날짜 범위",
  NULL: "NULL",
};
export function runOutcome(w: Workload): string {
  if (w.state === "SUCCEEDED" && (w.result?.failed ?? 0) > 0)
    return "완료 · 실패 포함";
  return w.state === "SUCCEEDED" ? "완료" : "";
}
