const UUID = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;
type Range = { start: bigint; end: bigint };

/** UUID별 겹치는 GTID 구간을 합쳐 트랜잭션 수를 셉니다. 지원하지 않는 형식은 0으로 추정하지 않습니다. */
export function countGtidTransactions(value: string | null): bigint | null {
  if (value === null) return null;
  if (value.trim() === "") return 0n;
  const groups = new Map<string, Range[]>();
  for (const entry of value.split(",")) {
    const [uuid, ...intervals] = entry.trim().split(":");
    if (!uuid || !UUID.test(uuid) || !intervals.length) return null;
    const ranges = groups.get(uuid.toLowerCase()) ?? [];
    for (const interval of intervals) {
      if (!/^[1-9][0-9]*(?:-[1-9][0-9]*)?$/.test(interval)) return null;
      const [first, last] = interval.split("-");
      const start = BigInt(first!);
      const end = BigInt(last ?? first!);
      if (end < start) return null;
      ranges.push({ start, end });
    }
    groups.set(uuid.toLowerCase(), ranges);
  }
  let count = 0n;
  for (const ranges of groups.values()) {
    ranges.sort((a, b) => (a.start < b.start ? -1 : a.start > b.start ? 1 : 0));
    let current: Range | undefined;
    for (const range of ranges) {
      if (!current) current = { ...range };
      else if (range.start <= current.end + 1n)
        current.end = current.end > range.end ? current.end : range.end;
      else {
        count += current.end - current.start + 1n;
        current = { ...range };
      }
    }
    if (current) count += current.end - current.start + 1n;
  }
  return count;
}

/** Primary 전체 이력 중 적용된 비율입니다. 관측 기준이 증가할 수 있어 완료 예정 시간으로 사용하지 않습니다. */
export function gtidCompletion(
  primary: string | null,
  missing: string | null,
  errant: string | null,
  current: boolean,
) {
  const total = countGtidTransactions(primary);
  const remaining = countGtidTransactions(missing);
  if (
    !current ||
    total === null ||
    remaining === null ||
    remaining > total ||
    errant !== ""
  )
    return null;
  const applied = total - remaining;
  return {
    total,
    applied,
    remaining,
    percent: total === 0n ? 100 : Number((applied * 10000n) / total) / 100,
  };
}
