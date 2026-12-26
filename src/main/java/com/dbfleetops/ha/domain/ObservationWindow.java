package com.dbfleetops.ha.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 현재 Controller 실행에서 발행한 표본만 보관한다. 재시작 시 연속 횟수는 이어받지 않는다. */
public class ObservationWindow {

    public enum Path {
        SERVICE,
        DIRECT,
        MANAGEMENT
    }

    public record Probe(String id, Path path, Instant requestedAt, Instant deadline) {}

    public record Sample(
            String probeId, Instant requestedAt, Instant receivedAt, boolean healthy) {}

    /** observedAt은 표본 수신 시각이며 validUntil은 기존 관측·미보고 기한 중 먼저 도달하는 만료 시각입니다. */
    public record PathState(
            boolean known,
            int failures,
            int successes,
            List<String> probeIds,
            Instant observedAt,
            Instant validUntil) {
        public PathState(boolean known, int failures, int successes, List<String> probeIds) {
            this(known, failures, successes, probeIds, null, null);
        }
    }

    private static class Track {
        private Probe pending;
        private Instant lastIssued;
        private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    }

    private final String instanceId;
    private final String serverUuid;
    private final long topologyVersion;
    private final EnumMap<Path, Track> tracks = new EnumMap<>(Path.class);

    public ObservationWindow(String instanceId, String serverUuid, long topologyVersion) {
        this.instanceId = Objects.requireNonNull(instanceId);
        this.serverUuid = Objects.requireNonNull(serverUuid);
        this.topologyVersion = topologyVersion;
        for (var path : Path.values()) {
            tracks.put(path, new Track());
        }
    }

    public long topologyVersion() {
        return topologyVersion;
    }

    public synchronized Probe issue(Path path, Instant requestedAt, Instant deadline) {
        if (!deadline.isAfter(requestedAt)) {
            throw new IllegalArgumentException("응답 기한은 요청 시각 이후여야 합니다.");
        }
        var track = tracks.get(path);
        if (track.lastIssued != null && !requestedAt.isAfter(track.lastIssued)) {
            throw new IllegalArgumentException("관측 요청 시각은 증가해야 합니다.");
        }
        // 미보고 표본을 건너뛰어 이전 장애 횟수를 이어가지 않는다.
        if (track.pending != null && !requestedAt.isBefore(track.pending.deadline())) {
            track.samples.clear();
        }
        var probe = new Probe(UUID.randomUUID().toString(), path, requestedAt, deadline);
        track.pending = probe;
        track.lastIssued = requestedAt;
        return probe;
    }

    public synchronized boolean report(
            String probeId,
            String instanceId,
            String serverUuid,
            long topologyVersion,
            boolean healthy,
            Instant receivedAt) {
        for (var track : tracks.values()) {
            var probe = track.pending;
            if (probe == null || !probe.id().equals(probeId)) {
                continue;
            }
            if (!this.instanceId.equals(instanceId)
                    || !this.serverUuid.equals(serverUuid)
                    || this.topologyVersion != topologyVersion
                    || receivedAt.isBefore(probe.requestedAt())
                    || receivedAt.isAfter(probe.deadline())) {
                track.samples.clear();
                track.pending = null;
                return false;
            }
            track.samples.addFirst(
                    new Sample(probe.id(), probe.requestedAt(), receivedAt, healthy));
            while (track.samples.size() > HAPolicy.MAX_CONSECUTIVE_SAMPLES) {
                track.samples.removeLast();
            }
            track.pending = null;
            return true;
        }
        return false;
    }

    public synchronized PathState state(Path path, Instant now, Duration freshness) {
        var track = tracks.get(path);
        var last = track.samples.peekFirst();
        if (last == null
                || now.isBefore(last.receivedAt())
                || !now.isBefore(last.requestedAt().plus(freshness))
                || (track.pending != null && !now.isBefore(track.pending.deadline()))) {
            return new PathState(false, 0, 0, List.of());
        }
        int count = 0;
        Instant newer = last.requestedAt();
        var ids = new java.util.ArrayList<String>();
        for (var sample : track.samples) {
            if (sample.healthy() != last.healthy()
                    || Duration.between(sample.requestedAt(), newer).compareTo(freshness) >= 0) {
                break;
            }
            ids.add(sample.probeId());
            count++;
            newer = sample.requestedAt();
        }
        Instant validUntil = last.requestedAt().plus(freshness);
        if (track.pending != null && track.pending.deadline().isBefore(validUntil)) {
            validUntil = track.pending.deadline();
        }
        return new PathState(
                true,
                last.healthy() ? 0 : count,
                last.healthy() ? count : 0,
                List.copyOf(ids),
                last.receivedAt(),
                validUntil);
    }
}
