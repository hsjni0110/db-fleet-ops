package com.dbfleetops.ha.domain;

/** 자동 전환에서 원본 최종 GTID를 확인할 수 없을 때 적용할 정책입니다. */
public enum FailoverStrategy {
    LOSSLESS,
    BEST_EFFORT
}
