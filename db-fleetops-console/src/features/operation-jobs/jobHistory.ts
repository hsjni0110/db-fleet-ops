import type {
  OperationJobResponse,
  DatabaseInstanceSummary,
} from "../../types";
import { operationalLabel } from "../../labels";
/** 조회한 작업 이력을 검색하고 생성 시각·작업 ID 내림차순으로 정렬합니다. */
export function filterJobHistory(
  jobs: OperationJobResponse[],
  databases: DatabaseInstanceSummary[],
  query: string,
  type: string,
  status: string,
) {
  const names = new Map(databases.map((db) => [db.id, db.name]));
  const terms = query.trim().toLocaleLowerCase().split(/\s+/).filter(Boolean);
  return jobs
    .filter(
      (job) =>
        (!type || job.jobType === type) &&
        (!status || job.status === status) &&
        terms.every((term) =>
          [
            job.jobId,
            job.targetDatabaseId,
            names.get(job.targetDatabaseId),
            job.requestedBy,
            job.jobType,
            operationalLabel(job.jobType),
            job.status,
            operationalLabel(job.status),
            job.resultCode,
            job.resultMessage,
          ]
            .join(" ")
            .toLocaleLowerCase()
            .includes(term),
        ),
    )
    .sort(
      (a, b) => b.createdAt.localeCompare(a.createdAt) || b.jobId - a.jobId,
    );
}
