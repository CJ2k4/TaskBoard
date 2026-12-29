import { test } from "node:test";
import assert from "node:assert/strict";

import type { BoardEvent } from "./board-events.ts";
import { fromSnapshot, receive, type SyncState } from "./board-sync.ts";

const event = (seq: number | null, type: BoardEvent["type"] = "CARD_UPDATED"): BoardEvent => ({
  type,
  boardId: "b",
  seq,
  actorId: "someone",
  clientId: null,
  at: "2026-01-01T00:00:00Z",
  payload: {},
});

const at = (lastSeq: number): SyncState => ({ lastSeq, held: [] });
const seqs = (events: BoardEvent[]) => events.map((e) => e.seq);

test("the next event is applied straight away", () => {
  const step = receive(at(4), [event(5)]);
  assert.deepEqual(seqs(step.ready), [5]);
  assert.equal(step.sync.lastSeq, 5);
  assert.equal(step.gap, false);
});

test("an early event waits for the missing one, then both go in order", () => {
  const first = receive(at(4), [event(6)]);
  assert.deepEqual(seqs(first.ready), []);
  assert.equal(first.gap, true);

  const second = receive(first.sync, [event(5)]);
  assert.deepEqual(seqs(second.ready), [5, 6]);
  assert.equal(second.gap, false);
});

test("an event already applied, or delivered twice, is dropped", () => {
  assert.deepEqual(seqs(receive(at(5), [event(5), event(3)]).ready), []);

  const held = receive(at(4), [event(6)]).sync;
  const step = receive(held, [event(6), event(5)]);
  assert.deepEqual(seqs(step.ready), [5, 6]);
});

test("a replay that overlaps the live feed applies each event once", () => {
  const live = receive(at(2), [event(5)]).sync; // 3 and 4 were missed
  const step = receive(live, [event(3), event(4), event(5)]);
  assert.deepEqual(seqs(step.ready), [3, 4, 5]);
  assert.equal(step.sync.lastSeq, 5);
  assert.equal(step.gap, false);
});

test("a snapshot keeps only the held events it doesn't already include", () => {
  const live = receive(at(2), [event(5), event(9), event(10)]).sync;
  const step = fromSnapshot(live, 8); // the reloaded board already reflects 5
  assert.deepEqual(seqs(step.ready), [9, 10]);
  assert.equal(step.sync.lastSeq, 10);
});

test("unnumbered events (presence, board deleted) are never held back", () => {
  const step = receive(at(4), [event(7), event(null, "PRESENCE")]);
  assert.deepEqual(
    step.ready.map((e) => e.type),
    ["PRESENCE"],
  );
  assert.equal(step.gap, true);
});
