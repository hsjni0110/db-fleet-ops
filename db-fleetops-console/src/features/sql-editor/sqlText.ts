/** 선택 영역이 있으면 선택한 SQL만 실행하고, 없으면 입력 전체를 실행합니다. */
export function executionText(
  text: string,
  start: number,
  end: number,
): string {
  return (end > start ? text.slice(start, end) : text).trim();
}
/** MySQL 식별자는 문자열 리터럴과 분리해 인용합니다. */
export function quoteIdentifier(value: string): string {
  return "`" + value.replaceAll("`", "``") + "`";
}
export function tablesSql(database: string): string {
  return `SHOW FULL TABLES FROM ${quoteIdentifier(database)}`;
}
export function columnsSql(database: string, table: string): string {
  return `SHOW FULL COLUMNS FROM ${quoteIdentifier(table)} FROM ${quoteIdentifier(database)}`;
}
