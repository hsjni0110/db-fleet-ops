package com.dbfleetops.ha.domain;

import java.util.*;

/** MySQL UUID 기반 GTID 구간만 허용합니다. 태그·잘못된 구간은 후보 비교를 차단합니다. */
public final class GtidSet {
    private final Map<String, List<Range>> intervals = new HashMap<>();

    public static GtidSet parse(String value) {
        if (value == null) throw new IllegalArgumentException("GTID 근거 누락");
        var result = new GtidSet();
        if (value.isBlank()) return result;
        for (String entry : value.split(",", -1)) {
            String[] parts = entry.trim().split(":", -1);
            if (parts.length < 2
                    || !parts[0].matches("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}"))
                throw new IllegalArgumentException("GTID UUID 형식 오류");
            var ranges =
                    result.intervals.computeIfAbsent(
                            parts[0].toLowerCase(Locale.ROOT), k -> new ArrayList<>());
            for (int i = 1; i < parts.length; i++) {
                if (!parts[i].matches("[1-9][0-9]*(-[1-9][0-9]*)?"))
                    throw new IllegalArgumentException("GTID 구간 형식 오류");
                String[] bounds = parts[i].split("-");
                long start = Long.parseLong(bounds[0]);
                long end = bounds.length == 1 ? start : Long.parseLong(bounds[1]);
                if (end < start) throw new IllegalArgumentException("GTID 역방향 구간");
                ranges.add(new Range(start, end));
            }
        }
        result.intervals.replaceAll((id, ranges) -> merge(ranges));
        return result;
    }

    private record Range(long start, long end) {
        boolean contains(Range other) {
            return start <= other.start && end >= other.end;
        }

        boolean touches(Range other) {
            return other.start <= end || end != Long.MAX_VALUE && other.start == end + 1;
        }
    }

    private static List<Range> merge(List<Range> ranges) {
        ranges.sort(Comparator.comparingLong(Range::start));
        var merged = new ArrayList<Range>();
        for (var range : ranges) {
            if (merged.isEmpty() || !merged.getLast().touches(range)) {
                merged.add(range);
            } else {
                var previous = merged.getLast();
                merged.set(
                        merged.size() - 1,
                        new Range(previous.start(), Math.max(previous.end(), range.end())));
            }
        }
        return merged;
    }

    public boolean contains(GtidSet other) {
        for (var entry : other.intervals.entrySet()) {
            var available = intervals.getOrDefault(entry.getKey(), List.of());
            for (var required : entry.getValue()) {
                if (!containsRange(available, required)) return false;
            }
        }
        return true;
    }

    private boolean containsRange(List<Range> available, Range required) {
        for (var range : available) {
            if (range.contains(required)) return true;
        }
        return false;
    }
}
