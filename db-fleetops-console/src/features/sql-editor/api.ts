import { http } from "../../api/http";
import type { SqlTarget, SqlExecution } from "./types";
let accessKey = "";
/** 운영자 키는 현재 페이지 세션 메모리에만 보관합니다. */
export function setEditorAccessKey(value: string) {
  accessKey = value;
}
/** SPA 안에서 다시 방문할 때만 기존 메모리 인증을 재사용합니다. */
export function hasEditorAccessKey() {
  return accessKey.length > 0;
}
const config = () => ({ headers: { "X-SQL-Editor-Key": accessKey } });
export const sqlEditorApi = {
  async targets() {
    return (await http.get<SqlTarget[]>("/api/sql-editor/targets", config()))
      .data;
  },
  async execute(requestId: string, databaseId: number, sql: string, expectedInstanceId: string, expectedServerUuid: string) {
    return (
      await http.post<SqlExecution>(
        "/api/sql-editor/executions",
        { requestId, databaseId, sql, expectedInstanceId, expectedServerUuid },
        config(),
      )
    ).data;
  },
  async get(id: string) {
    return (
      await http.get<SqlExecution>(`/api/sql-editor/executions/${id}`, config())
    ).data;
  },
};
