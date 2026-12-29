import { describe, test } from "node:test";
import assert from "node:assert/strict";

import type { BoardDetail, Card, Column } from "./boards.ts";
import { applyBoardEvent, settleCard, type BoardEvent, type BoardEventType } from "./board-events.ts";

const T0 = "2026-12-01T10:00:00Z";
const T1 = "2026-12-01T10:00:01Z";

const column = (id: string, rank: string): Column =>
  ({ id, boardId: "b", title: id, rank, createdAt: T0, updatedAt: T0 });

const card = (id: string, columnId: string, rank: string, updatedAt = T0): Card =>
  ({ id, columnId, boardId: "b", title: id, description: null, label: null, assigneeId: null, editedBy: null, rank, createdAt: T0, updatedAt });

/** A board from `{ columnId: [cardId, …] }` in display order; ranks are assigned in that order. */
function board(layout: Record<string, string[]>): BoardDetail {
  const columns = Object.entries(layout).map(([id, cards], i) => ({
    column: column(id, `c${i}`),
    cards: cards.map((cardId, j) => card(cardId, id, `m${j}`)),
  }));
  return { id: "b", name: "Board", description: null, ownerId: "u", myRole: "OWNER", createdAt: T0, updatedAt: T0, seq: 0, columns };
}

const event = (type: BoardEventType, payload: unknown): BoardEvent =>
  ({ type, boardId: "b", seq: 1, actorId: "someone", clientId: null, at: T0, payload });

/** What a user sees: each column's card titles, columns left to right. */
const view = (b: BoardDetail) => Object.fromEntries(b.columns.map((c) => [c.column.id, c.cards.map((x) => x.title)]));

describe("applyBoardEvent", () => {
  test("a created card lands in its column by rank, not at the end", () => {
    const next = applyBoardEvent(board({ todo: ["a", "b"] }), event("CARD_CREATED", card("new", "todo", "m0x")));
    assert.deepEqual(view(next), { todo: ["a", "new", "b"] });
  });

  test("an updated card keeps its place", () => {
    const edited = { ...card("a", "todo", "m0", T1), title: "renamed" };
    const next = applyBoardEvent(board({ todo: ["a", "b"] }), event("CARD_UPDATED", edited));
    assert.deepEqual(view(next), { todo: ["renamed", "b"] });
  });

  test("a card moved across columns leaves the old one and sorts into the new one", () => {
    const next = applyBoardEvent(board({ todo: ["a", "b"], done: ["c", "d"] }), event("CARD_MOVED", card("a", "done", "m1x")));
    assert.deepEqual(view(next), { todo: ["b"], done: ["c", "d", "a"] });
  });

  test("a deleted card leaves the board", () => {
    const next = applyBoardEvent(board({ todo: ["a", "b"] }), event("CARD_DELETED", { id: "a" }));
    assert.deepEqual(view(next), { todo: ["b"] });
  });

  test("a restored card comes back in rank order", () => {
    const next = applyBoardEvent(board({ todo: ["a", "b"] }), event("CARD_RESTORED", card("back", "todo", "m2")));
    assert.deepEqual(view(next), { todo: ["a", "b", "back"] });
  });

  test("a card for a column we don't hold is ignored", () => {
    const before = board({ todo: ["a"] });
    assert.equal(applyBoardEvent(before, event("CARD_CREATED", card("x", "unknown", "m0"))), before);
  });

  test("a moved column re-sorts the columns and keeps its cards", () => {
    const next = applyBoardEvent(board({ todo: ["a"], doing: ["b"], done: ["c"] }), event("COLUMN_MOVED", column("done", "a")));
    assert.deepEqual(Object.keys(view(next)), ["done", "todo", "doing"]);
    assert.deepEqual(view(next).done, ["c"]);
  });

  test("a created column appears empty; a deleted one disappears", () => {
    const added = applyBoardEvent(board({ todo: ["a"] }), event("COLUMN_CREATED", column("later", "c9")));
    assert.deepEqual(view(added), { todo: ["a"], later: [] });
    assert.deepEqual(view(applyBoardEvent(added, event("COLUMN_DELETED", { id: "todo" }))), { later: [] });
  });

  test("re-spaced ranks re-sort a column the server ran out of room in", () => {
    // Held: long stale ranks. The server re-spaced to short ones and put "new" last.
    const stale: BoardDetail = { ...board({}), columns: [{ column: column("todo", "c0"), cards: [card("a", "todo", "zzzy"), card("b", "todo", "zzzz")] }] };
    const respaced = applyBoardEvent(stale, event("CARDS_RESPACED", {
      columnId: "todo",
      ranks: [{ id: "a", rank: "i" }, { id: "b", rank: "r" }, { id: "new", rank: "v" }],
    }));
    const next = applyBoardEvent(respaced, event("CARD_CREATED", card("new", "todo", "v")));
    assert.deepEqual(view(next), { todo: ["a", "b", "new"] });
  });

  test("events that aren't board data leave it untouched", () => {
    const before = board({ todo: ["a"] });
    assert.equal(applyBoardEvent(before, event("PRESENCE", [])), before);
  });

  test("never mutates the board it was given", () => {
    const before = board({ todo: ["a", "b"], done: [] });
    const copy = structuredClone(before);
    applyBoardEvent(before, event("CARD_MOVED", card("a", "done", "m0")));
    assert.deepEqual(before, copy);
  });
});

describe("settleCard", () => {
  test("adopts the server's column for our move", () => {
    const next = settleCard(board({ todo: ["a"], done: [] }), card("a", "done", "m0", T1));
    assert.deepEqual(view(next), { todo: [], done: ["a"] });
  });

  test("ignores a reply older than what a live event already showed", () => {
    const later = applyBoardEvent(board({ todo: ["a"], left: [], right: [] }), event("CARD_MOVED", card("a", "left", "m0", T1)));
    const next = settleCard(later, card("a", "right", "m0", T0));
    assert.deepEqual(view(next), { todo: [], left: ["a"], right: [] });
  });

  test("does not bring back a card that was binned meanwhile", () => {
    const binned = board({ todo: [] });
    assert.equal(settleCard(binned, card("a", "todo", "m0")), binned);
  });
});
