/** 화면 색상 기준이며 HA·자동 확장 정책에는 영향을 주지 않는다. */
export interface LoadThreshold {
  warning: number | null;
  critical: number | null;
}
export interface LoadThresholds {
  cpu: LoadThreshold;
  memory: LoadThreshold;
  read: LoadThreshold;
  write: LoadThreshold;
  select: LoadThreshold;
}
export function defaultLoadThresholds(): LoadThresholds {
  return {
    cpu: { warning: 70, critical: 90 },
    memory: { warning: 75, critical: 90 },
    read: { warning: null, critical: null },
    write: { warning: null, critical: null },
    select: { warning: null, critical: null },
  };
}
export function thresholdValid(t: LoadThreshold) {
  return (
    (t.warning == null && t.critical == null) ||
    (typeof t.warning === "number" &&
      typeof t.critical === "number" &&
      Number.isFinite(t.warning) &&
      Number.isFinite(t.critical) &&
      t.warning > 0 &&
      t.critical > t.warning)
  );
}
/** 미관측·미설정은 중립색이다. 주의~위험 구간에서 배경과 막대를 점진적으로 붉게 만든다. */
export function loadStyle(
  value: number | null | undefined,
  threshold: LoadThreshold,
) {
  if (
    value == null ||
    !Number.isFinite(value) ||
    value < 0 ||
    !thresholdValid(threshold) ||
    threshold.warning == null ||
    threshold.critical == null ||
    value < threshold.warning
  )
    return {};
  const intensity = Math.min(
    1,
    (value - threshold.warning) / (threshold.critical - threshold.warning),
  );
  const hue = Math.round(32 * (1 - intensity));
  return {
    "--load-ink": `hsl(${hue} 72% 34%)`,
    "--load-fill": `hsl(${hue} 72% 45%)`,
    "--load-background": `hsl(${hue} 85% ${96 - intensity * 6}%)`,
    "--load-border": `hsl(${hue} 60% 78%)`,
  };
}
export function usagePercent(
  used: number | null | undefined,
  limit: number | null | undefined,
) {
  return used != null && limit != null && used >= 0 && limit > 0
    ? (used / limit) * 100
    : null;
}
