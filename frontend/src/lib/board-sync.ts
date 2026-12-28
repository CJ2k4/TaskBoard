/**
 * Puts a board's events in order. The server numbers every change per board (`seq`), so the
 * client can apply each exactly once, in order, and notice when one is missing.
 *
 * Live events can arrive out of order (each request broadcasts from its own thread) or twice (a
 * replay overlapping the live feed), and some may never arrive (a dropped connection). `receive`
 * holds anything that comes early, drops anything already applied, and reports a gap so the caller
 * can fetch the missing events. Pure: no React, no I/O.
 */

import type { BoardEvent } from "./board-events.ts";

export type SyncState = {
  /** The last event already reflected in the board on screen. */
  lastSeq: number;
  /** Events that arrived ahead of a missing one, oldest first. */
  held: BoardEvent[];
};

export type SyncStep = {
  sync: SyncState;
  /** Apply these, in this order. */
  ready: BoardEvent[];
  /** Something is still missing: `held` is waiting on it. */
  gap: boolean;
};

/** A board snapshot was loaded at `seq`: start from there, keeping held events it doesn't cover. */
export function fromSnapshot(sync: SyncState | null, seq: number): SyncStep {
  return receive({ lastSeq: seq, held: (sync?.held ?? []).filter((e) => e.seq! > seq) }, []);
}

/** Take events in any order (live or replayed); release every one that's now next in line. */
export function receive(sync: SyncState, incoming: BoardEvent[]): SyncStep {
  const ready: BoardEvent[] = [];
  const held = [...sync.held];
  for (const event of incoming) {
    if (event.seq === null) {
      ready.push(event); // Presence and a deleted board aren't numbered: nothing to order.
    } else if (event.seq > sync.lastSeq && !held.some((h) => h.seq === event.seq)) {
      held.push(event);
    }
  }
  held.sort((a, b) => a.seq! - b.seq!);

  let lastSeq = sync.lastSeq;
  while (held.length > 0 && held[0].seq === lastSeq + 1) {
    ready.push(held.shift()!);
    lastSeq += 1;
  }
  return { sync: { lastSeq, held }, ready, gap: held.length > 0 };
}
