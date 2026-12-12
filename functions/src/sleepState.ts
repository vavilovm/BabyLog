/** Compute active ownership inside the household transaction, preserving competing records. */
export function sleepWriteState(
  activeSleepId: unknown,
  remoteId: unknown,
  endedAt: unknown,
  deletedAt: unknown
): {conflict: boolean; pointer: unknown | undefined} {
  const active = endedAt == null && deletedAt == null;
  const conflict = active && !!activeSleepId && activeSleepId !== remoteId;
  if (conflict) return {conflict: true, pointer: undefined};
  if (active) return {conflict: false, pointer: remoteId};
  return {conflict: false, pointer: activeSleepId === remoteId ? null : undefined};
}

// Both phones can close the same document while offline. Keep the highest
// update timestamp so even the phone with the later tap accepts the result.
// Manual edits replace the document without wakeTap and keep normal ordering.
export function mergeWakeTaps(
  current: Record<string, unknown> | undefined,
  incoming: Record<string, unknown>
): Record<string, unknown> | undefined {
  if (current?.wakeTap !== true || incoming.wakeTap !== true ||
      current.deletedAt != null || incoming.deletedAt != null ||
      current.startedAt !== incoming.startedAt ||
      typeof current.endedAt !== "number" || typeof incoming.endedAt !== "number" ||
      typeof current.updatedAt !== "number" || typeof incoming.updatedAt !== "number") {
    return undefined;
  }
  return {
    ...incoming,
    endedAt: Math.min(current.endedAt, incoming.endedAt),
    updatedAt: Math.max(current.updatedAt, incoming.updatedAt),
  };
}
