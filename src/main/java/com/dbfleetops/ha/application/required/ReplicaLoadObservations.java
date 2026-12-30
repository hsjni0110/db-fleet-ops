package com.dbfleetops.ha.application.required;

import com.dbfleetops.ha.domain.ReadScalePolicy;

import java.time.Instant;
import java.util.List;

/** 현재 Replica 식별과 관측 신선도를 검증한 자원 부하를 제공한다. */
public interface ReplicaLoadObservations {
    record Result(ReadScalePolicy.Sample sample, String blockedReason) {}

    Result read(List<String> instanceIds, Instant now, boolean requireDisk);
}
