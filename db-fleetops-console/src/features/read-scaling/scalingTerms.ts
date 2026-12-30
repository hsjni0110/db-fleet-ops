/** Auto Scaling 조회 화면과 설정 폼에서 함께 사용하는 용어 설명입니다. */
export const scalingTerms = {
  ready: {
    label: "읽기 가능 Replica",
    help: "복제 상태와 읽기 라우팅 조건을 충족해 읽기 요청을 받을 수 있는 Replica 수입니다. 할당된 Replica 수에 포함됩니다.",
  },
  allocated: {
    label: "할당된 Replica",
    help: "현재 관리 중인 Replica 수입니다. 읽기 가능한 노드뿐 아니라 생성 중·연결 종료 대기·실패 상태도 포함합니다. Primary, 차단(BLOCKED), 중지(STOPPED) 상태는 제외합니다. 모두 정상이라는 뜻은 아닙니다.",
  },
  target: {
    label: "목표 Replica",
    help: "클러스터가 유지하려는 Replica 수입니다. 증설·축소 작업이 진행 중이면 할당된 수나 읽기 가능한 수와 다를 수 있습니다.",
  },
  outCpu: {
    label: "증설 CPU (%)",
    help: "Replica에 할당된 CPU 용량 대비 사용률입니다. 사용자 SELECT 활동이 있고 이 기준 이상인 부하가 증설 판단 기간 동안 지속되면 한 대 증설합니다.",
  },
  inCpu: {
    label: "축소 CPU (%)",
    help: "모든 Replica의 CPU가 이 값 미만이고 실행 중인 쿼리가 없는 상태가 축소 판단 기간 동안 유지되면 한 대 줄입니다. 최소 Replica 수는 유지합니다.",
  },
  diskRead: {
    label: "증설 Disk Read (MiB/s)",
    help: "사용자 읽기가 있을 때 CPU 조건과 별개로 증설을 판단할 Disk Read 처리량입니다. 디스크 사용률이 아니므로 실측 기준을 입력하세요. 0이면 Disk Read 증설 조건을 사용하지 않습니다. 축소에는 Disk Read를 사용하지 않습니다.",
  },
  window: {
    label: "증설 / 축소 판단 기간",
    help: "증설 또는 축소 조건이 연속으로 유지되어야 하는 시간입니다. 잠깐 발생한 부하 변화로 Replica 수가 바뀌지 않도록 합니다.",
  },
  cooldown: {
    label: "Cooldown",
    help: "변경 완료 후 다음 증설 전에 기다리는 시간입니다. 축소는 이 대기 시간과 별도로 저부하 지속 시간을 측정합니다.",
  },
  metrics: {
    label: "Agent 관측",
    help: "읽기 가능한 Replica의 CPU·Disk Read·사용자 SELECT·실행 중 쿼리와 Docker 호스트 여유 자원을 수집합니다. 15초 이상 지난 관측은 사용하지 않습니다.",
  },
} as const;
