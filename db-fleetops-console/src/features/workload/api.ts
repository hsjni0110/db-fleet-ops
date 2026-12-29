import { http } from "../../api/http";
import type { Spec, Workload } from "./types";
/** 비동기 작업 생성에는 UUID 요청 키를, 실행 재확인에는 동일한 키를 사용합니다. */
export const workloadApi = {
  async list() {
    return (await http.get<Workload[]>("/api/workloads")).data;
  },
  async get(id: string) {
    return (await http.get<Workload>(`/api/workloads/${id}`)).data;
  },
  async inspect(clusterId: string, spec: Spec) {
    return (
      await http.post<Workload>("/api/workloads/inspect", {
        requestId: crypto.randomUUID(),
        clusterId,
        spec,
      })
    ).data;
  },
  async preview(clusterId: string, spec: Spec) {
    return (
      await http.post<Workload>("/api/workloads/preview", {
        requestId: crypto.randomUUID(),
        clusterId,
        spec,
      })
    ).data;
  },
  async start(previewId: string, requestId: string) {
    return (
      await http.post<Workload>("/api/workloads/start", {
        requestId,
        previewId,
      })
    ).data;
  },
  async stop(id: string) {
    return (await http.post<Workload>(`/api/workloads/${id}/stop`)).data;
  },
};
