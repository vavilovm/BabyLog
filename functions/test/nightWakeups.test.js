const assert = require("node:assert/strict");
const { test } = require("node:test");
const { parseCommand, validatePayload } = require("../lib/contracts");
const { applyNightWakeups } = require("../lib/nightWakeups");

test("night wake-up commands accept a seed or a single adjustment", () => {
  const base = { householdId: "family", eveningEpochDay: 20785 };
  const command = "NIGHT_WAKEUPS_V1";
  const parsed = parseCommand({ commandId: "wake-1", command, payload: { ...base, delta: 1 } });
  validatePayload(parsed.command, parsed.payload);
  validatePayload(command, { ...base, seedCount: 0 });
  for (const invalid of [
    { ...base, delta: 1, seedCount: 2 },
    { ...base, delta: -2 },
    { ...base, seedCount: -1 },
    { ...base, eveningEpochDay: 1.5, delta: 0 },
    { ...base, householdId: "", delta: 1 },
  ]) {
    assert.throws(() => validatePayload(command, invalid), { code: "invalid-argument" });
  }
});

test("legacy totals merge without overwriting or repeating later corrections", () => {
  const empty = { count: 0, legacyBaseline: 0 };
  const first = applyNightWakeups(empty, { seedCount: 2 });
  const corrected = applyNightWakeups(first, { delta: -1 });
  assert.deepEqual(applyNightWakeups(corrected, { seedCount: 2 }), corrected);
  assert.deepEqual(applyNightWakeups(corrected, { seedCount: 4 }), {
    count: 3, legacyBaseline: 4,
  });
});

test("each new tap changes the shared count and corrections stop at zero", () => {
  const empty = { count: 0, legacyBaseline: 0 };
  const added = applyNightWakeups(applyNightWakeups(empty, { delta: 1 }), { delta: 1 });
  assert.equal(added.count, 2);
  assert.deepEqual(applyNightWakeups(added, { delta: 0 }), added);
  assert.deepEqual(applyNightWakeups(empty, { delta: -1 }), empty);
});
