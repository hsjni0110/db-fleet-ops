export type ObservationTone = "healthy" | "warning" | "failed" | "unknown";

/** 현재 관측 표시용 노드입니다. role은 구성 역할이며 쓰기 가능 여부를 보장하지 않습니다. */
export interface TopologyNode {
  id: string;
  role: string;
  status: string;
  tone: ObservationTone;
  reason: string;
  observedAt: string | null;
  lag: string;
  routing: string;
}
export interface TopologyEdge {
  id: string;
  source: string;
  target: string;
  kind: "write" | "read" | "replication";
  label: string;
  active: boolean;
}
/** 서버에서 영속 기록 또는 기존 실행 근거를 확인한 사건입니다. */
export interface TransitionEvent {
  id: string;
  sequence: number;
  phase: string;
  status: string;
  targetInstanceId: string | null;
  occurredAt: string | null;
  recordedAt: string | null;
  reason: string | null;
  evidenceSource: string;
}
export interface TransitionTimeline {
  transitionId: string;
  sourceInstanceId: string;
  targetInstanceId: string;
  events: TransitionEvent[];
  coverage: string;
  evidence?: Record<string, string | boolean>;
  evidenceRecordedAt?: string | null;
}
