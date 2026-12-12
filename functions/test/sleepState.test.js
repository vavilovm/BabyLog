const test = require("node:test");
const assert = require("node:assert/strict");
const {sleepWriteState} = require("../lib/sleepState.js");

test("first start owns the household timer and repeated start preserves it", () => {
  assert.deepEqual(sleepWriteState(null, "a", null, null), {conflict: false, pointer: "a"});
  assert.deepEqual(sleepWriteState("a", "a", null, null), {conflict: false, pointer: "a"});
});
test("a competing offline start is preserved as a conflict without replacing the owner", () => {
  assert.deepEqual(sleepWriteState("a", "b", null, null), {conflict: true, pointer: undefined});
});
test("closing the owner releases the timer, closing another record cannot release it", () => {
  assert.deepEqual(sleepWriteState("a", "a", 2000, null), {conflict: false, pointer: null});
  assert.deepEqual(sleepWriteState("a", "b", 2000, null), {conflict: false, pointer: undefined});
});
test("deleting the owning record releases its timer", () => {
  assert.deepEqual(sleepWriteState("a", "a", null, 3000), {conflict: false, pointer: null});
});

const {mergeWakeTaps} = require("../lib/sleepState.js");
const early = {wakeTap: true, startedAt: 100, endedAt: 200, updatedAt: 201};
const late = {wakeTap: true, startedAt: 100, endedAt: 300, updatedAt: 301};

test("two offline stops on one sleep converge in either upload order", () => {
  for (const [a, b] of [[early, late], [late, early]]) {
    const merged = mergeWakeTaps(a, b);
    assert.deepEqual(merged, {...early, updatedAt: 301});
    assert.deepEqual(mergeWakeTaps(merged, late), merged);
  }
});

test("manual corrections, deletes and other sleep windows are not competing taps", () => {
  for (const other of [undefined, {...late, wakeTap: undefined}, {...late, deletedAt: 400},
    {...late, startedAt: 120}, {...late, endedAt: null}]) {
    assert.equal(mergeWakeTaps(other, early), undefined);
    if (other) assert.equal(mergeWakeTaps(early, other), undefined);
  }
});
