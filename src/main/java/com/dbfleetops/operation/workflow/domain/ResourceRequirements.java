package com.dbfleetops.operation.workflow.domain;

/** CPU 코어 수와 메모리·디스크 바이트 수로 표현한 예약 자원이다. 모든 값은 유한한 0 이상이다. */
public record ResourceRequirements(double cpu, long memoryBytes, long storageBytes) {
    public static final ResourceRequirements NONE = new ResourceRequirements(0, 0, 0);

    public ResourceRequirements {
        if (!Double.isFinite(cpu) || cpu < 0 || memoryBytes < 0 || storageBytes < 0) {
            throw new IllegalArgumentException("자원 요청은 유한한 0 이상이어야 합니다.");
        }
    }

    /** 이미 예약된 몫을 뺀 예산 안에서 현재 요청을 수용할 수 있는지 판단한다. 실제 예약은 변경하지 않는다. */
    public boolean fits(ResourceRequirements budget, ResourceRequirements reserved) {
        return cpu <= budget.cpu - reserved.cpu
                && memoryBytes <= budget.memoryBytes - reserved.memoryBytes
                && storageBytes <= budget.storageBytes - reserved.storageBytes;
    }
}
