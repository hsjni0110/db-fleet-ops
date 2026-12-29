import { formatMetric } from "./workloadPresentation";
import type { Column, Rule, RuleKind, Schema, Workload } from "./types";
export const defaultOptions = () => ({
  concurrency: 4,
  tps: 100,
  durationSeconds: 30,
  rowsPerTransaction: 1,
  seed: 1,
});
export const isGenerated = (column: Column) =>
  /auto_increment|(?:stored|virtual)\s+generated/i.test(column.extra);
export const selectableDatabases = (names: string[]) =>
  names.filter(
    (name) =>
      !["mysql", "sys", "information_schema", "performance_schema"].includes(
        name.toLowerCase(),
      ),
  );
export const editableColumns = (schema: Schema) =>
  schema.columns.filter(
    (c) =>
      !isGenerated(c) &&
      !schema.foreignKeys?.some((f) => f.columns.includes(c.name)),
  );
export function ruleKinds(c: Column): RuleKind[] {
  const kinds: RuleKind[] = ["CONSTANT", "CHOICE"];
  if (/^(tinyint|smallint|mediumint|int|integer|bigint)$/.test(c.dataType))
    kinds.push("SEQUENCE", "INTEGER");
  if (/^(decimal|numeric)$/.test(c.dataType)) kinds.push("DECIMAL");
  if (/char|text/.test(c.dataType)) kinds.push("TEMPLATE", "UUID");
  if (/^(date|datetime|timestamp)$/.test(c.dataType)) kinds.push("DATE");
  if (c.defaultValue !== null || c.nullable) kinds.unshift("DEFAULT");
  if (c.nullable) kinds.push("NULL");
  return kinds;
}
export function initialRules(schema: Schema): Rule[] {
  return editableColumns(schema).map((c) => ({
    column: c.name,
    kind: ruleKinds(c)[0]!,
    value: "",
    start: "1",
    step: "1",
    min: "",
    max: "",
    values: [],
    template: "{runId}-{sequence}",
    nullPercent: 0,
  }));
}
export function parseTuples(raw: string, width: number): string[][] {
  const tuples: unknown = JSON.parse(raw);
  if (
    !Array.isArray(tuples) ||
    !tuples.length ||
    tuples.some(
      (row) =>
        !Array.isArray(row) ||
        row.length !== width ||
        row.some((v) => typeof v !== "string"),
    )
  )
    throw new Error("FK 튜플은 컬럼 순서대로 문자열 JSON 배열을 입력하세요.");
  return tuples as string[][];
}
export const activeRuntime = (w: Workload) => !w.runtimeStopped;
export const needsPoll = (w: Workload) =>
  ["QUEUED", "RUNNING"].includes(w.state) || activeRuntime(w);
export const metric = (value: unknown) =>
  formatMetric(value, typeof value === "number" && !Number.isInteger(value));
export const stateLabel = (w: Workload) =>
  ({
    QUEUED: "대기",
    RUNNING: "실행 중",
    SUCCEEDED: "완료",
    STOPPED: "중지",
    FAILED: "실패",
    REQUIRES_INSPECTION: "결과 미확정 · 확인 필요",
  })[w.state];
/** 대상과 입력 버전이 일치하는 비동기 응답만 수락합니다. */
export function createRequestGuard() {
  let version = 0;
  return {
    invalidate: () => ++version,
    capture: () => version,
    current: (ticket: number) => ticket === version,
  };
}
export function canStart(
  w: Workload | null,
  clusterId: string,
  databaseName: string,
  tableName: string,
) {
  return (
    !!w &&
    w.kind === "PREVIEW" &&
    w.state === "SUCCEEDED" &&
    w.runtimeStopped &&
    w.clusterId === clusterId &&
    w.spec.databaseName === databaseName &&
    w.spec.tableName === tableName &&
    (w.spec.operation === "SELECT"
      ? !!w.spec.query &&
        Array.isArray(w.result?.blockedReasons) &&
        !w.result.blockedReasons.length
      : !!w.result?.schema?.fingerprint &&
        !(
          w.result.blockedReasons?.length ||
          w.result.schema.blockedReasons?.length
        ))
  );
}
