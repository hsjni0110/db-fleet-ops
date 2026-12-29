import type { Column, Schema } from "./types";

export type ReadPattern = "range" | "period" | "sort" | "group";
/** SQL 생성에만 사용하는 입력이다. 실제 실행 대상·권한·시간 제한은 기존 실행 계약에서 검증한다. */
export interface SelectDraft {
  column: string;
  pattern: ReadPattern;
  projection: string[];
  lower: string;
  upper: string;
  direction: "ASC" | "DESC";
  aggregate: "COUNT" | "SUM" | "AVG";
  aggregateColumn: string;
  limit: number;
}
export const readPatterns = [
  { id: "range", label: "범위 조회", hint: "시작값 이상 · 종료값 미만" },
  { id: "period", label: "기간 조회", hint: "시작일 이상 · 종료일 미만" },
  { id: "sort", label: "정렬 조회", hint: "오름차순 · 내림차순" },
  { id: "group", label: "그룹 집계", hint: "그룹별 건수 · 합계 · 평균" },
] as const;
export function numericColumn(column: Column) {
  return /^(tinyint|smallint|mediumint|int|integer|bigint|decimal|numeric|float|double|real)$/.test(
    column.dataType.toLowerCase(),
  );
}
export function dateColumn(column: Column) {
  return /^(date|datetime|timestamp)$/.test(column.dataType.toLowerCase());
}
export function supportsPattern(column: Column, pattern: ReadPattern) {
  if (pattern === "period") return dateColumn(column);
  if (pattern === "range")
    return (
      numericColumn(column) ||
      /^(char|varchar|enum)$/.test(column.dataType.toLowerCase())
    );
  return !/^(json|geometry|point|linestring|polygon|multipoint|multilinestring|multipolygon|geometrycollection|blob|tinyblob|mediumblob|longblob|binary|varbinary)$/.test(
    column.dataType.toLowerCase(),
  );
}
export function suggestedPattern(column: Column): ReadPattern {
  return dateColumn(column)
    ? "period"
    : numericColumn(column)
      ? "range"
      : "group";
}
const quote = (value: string) => "`" + value.replaceAll("`", "``") + "`";
function literal(value: string) {
  if (/[\\\x00-\x1f]/.test(value))
    throw new Error("조건 값에 제어 문자나 역슬래시를 사용할 수 없습니다.");
  return "'" + value.replaceAll("'", "''") + "'";
}
function decimal(value: string) {
  if (value.length > 80 || !/^-?\d+(\.\d+)?$/.test(value))
    throw new Error("범위에 숫자를 입력하세요.");
  return value;
}
function orderedNumbers(lower: string, upper: string) {
  const scale = Math.max(
    lower.split(".")[1]?.length ?? 0,
    upper.split(".")[1]?.length ?? 0,
  );
  const integer = (v: string) => {
    const [whole, fraction = ""] = v.split(".");
    return BigInt(whole! + fraction.padEnd(scale, "0"));
  };
  return integer(lower) < integer(upper);
}
function dateValue(value: string, dateOnly: boolean) {
  const expression = dateOnly
    ? /^\d{4}-\d{2}-\d{2}$/
    : /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2})?$/;
  const normalized = dateOnly
    ? value + "T00:00:00"
    : value.length === 16
      ? value + ":00"
      : value;
  const parsed = new Date(normalized + "Z");
  if (
    !expression.test(value) ||
    Number.isNaN(parsed.getTime()) ||
    parsed.toISOString().slice(0, 19) !== normalized
  )
    throw new Error("올바른 시작·종료 날짜를 입력하세요.");
  return literal(value.replace("T", " "));
}
/** 스키마에 존재하는 식별자만 사용하고 숫자 정밀도를 유지해 단일 SELECT를 생성한다. */
export function buildSelect(schema: Schema, draft: SelectDraft): string {
  const column = schema.columns.find((c) => c.name === draft.column);
  if (!column || !supportsPattern(column, draft.pattern))
    throw new Error("이 조회 유형에 사용할 컬럼을 선택하세요.");
  if (
    !Number.isInteger(draft.limit) ||
    draft.limit < 1 ||
    draft.limit > 1000000
  )
    throw new Error("반환 행 제한은 1~1,000,000으로 입력하세요.");
  const from = `FROM ${quote(schema.databaseName)}.${quote(schema.tableName)}`;
  const key = quote(column.name);
  if (draft.pattern === "group") {
    if (!["COUNT", "SUM", "AVG"].includes(draft.aggregate))
      throw new Error("집계 함수를 선택하세요.");
    const valueColumn = schema.columns.find(
      (c) => c.name === draft.aggregateColumn,
    );
    if (
      draft.aggregate !== "COUNT" &&
      (!valueColumn || !numericColumn(valueColumn))
    )
      throw new Error("합계·평균을 계산할 숫자 컬럼을 선택하세요.");
    const aggregate =
      draft.aggregate === "COUNT"
        ? "COUNT(*)"
        : `${draft.aggregate}(${quote(valueColumn!.name)})`;
    return `SELECT ${key}, ${aggregate} AS ${quote("aggregate_value")}\n${from}\nGROUP BY ${key}\nORDER BY ${aggregate} DESC\nLIMIT ${draft.limit};`;
  }
  if (
    !draft.projection.length ||
    draft.projection.some(
      (name) => !schema.columns.some((c) => c.name === name),
    )
  )
    throw new Error("반환할 컬럼을 하나 이상 선택하세요.");
  const projection = [...new Set(draft.projection)].map(quote).join(", ");
  const lines = [`SELECT ${projection}`, from];
  if (draft.pattern === "range") {
    if (!draft.lower.trim() || !draft.upper.trim())
      throw new Error("범위의 시작값과 종료값을 입력하세요.");
    const numeric = numericColumn(column);
    const low = numeric ? decimal(draft.lower.trim()) : literal(draft.lower);
    const high = numeric ? decimal(draft.upper.trim()) : literal(draft.upper);
    if (numeric && !orderedNumbers(low, high))
      throw new Error("종료값은 시작값보다 커야 합니다.");
    lines.push(`WHERE ${key} >= ${low}\n  AND ${key} < ${high}`);
  }
  if (draft.pattern === "period") {
    const low = dateValue(
      draft.lower,
      column.dataType.toLowerCase() === "date",
    );
    const high = dateValue(
      draft.upper,
      column.dataType.toLowerCase() === "date",
    );
    if (draft.lower >= draft.upper)
      throw new Error("종료일은 시작일보다 뒤여야 합니다.");
    lines.push(`WHERE ${key} >= ${low}\n  AND ${key} < ${high}`);
  }
  if (!["ASC", "DESC"].includes(draft.direction))
    throw new Error("정렬 방향을 선택하세요.");
  const tie =
    schema.indexes
      .find((i) => i.name === "PRIMARY")
      ?.columns.filter(
        (c) =>
          c !== column.name && schema.columns.some((col) => col.name === c),
      ) ?? [];
  lines.push(
    `ORDER BY ${[key, ...tie.map(quote)].map((c) => `${c} ${draft.direction}`).join(", ")}`,
  );
  lines.push(`LIMIT ${draft.limit};`);
  return lines.join("\n");
}
