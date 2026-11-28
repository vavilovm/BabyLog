type NightWakeups = {count: number; legacyBaseline: number};

export function applyNightWakeups(
  current: NightWakeups,
  change: {seedCount?: number; delta?: number}
): NightWakeups {
  // Two old devices may have counted the same wakes. Only add the increase
  // over the highest imported total. Keep later corrections separate.
  const legacyBaseline = Math.max(current.legacyBaseline, change.seedCount ?? 0);
  const count = current.count + legacyBaseline - current.legacyBaseline + (change.delta ?? 0);
  return {legacyBaseline, count: Math.max(0, Math.min(count, 2147483647))};
}
