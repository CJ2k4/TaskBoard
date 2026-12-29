import { test } from "node:test";
import assert from "node:assert/strict";

import type { Card } from "./boards.ts";
import { changes, rebase, resolve, startEdit } from "./card-edit.ts";

const card = (over: Partial<Card> = {}): Card => ({
  id: "c",
  columnId: "col",
  boardId: "b",
  title: "Draft",
  description: null,
  label: null,
  assigneeId: null,
  editedBy: null,
  rank: "0|m",
  createdAt: "2026-01-01T00:00:00Z",
  updatedAt: "2026-01-01T00:00:00Z",
  ...over,
});

test("saves only touched fields, each with the value it started from", () => {
  const edit = startEdit(card({ label: "API" }));
  edit.draft.title = "  Final ";
  edit.draft.label = "";
  assert.deepEqual(changes(edit), {
    title: { from: "Draft", to: "Final" },
    label: { from: "API", to: null },
  });
  assert.deepEqual(changes(startEdit(card())), {});
});

test("untouched fields follow someone else's change", () => {
  const edit = startEdit(card());
  edit.draft.title = "Mine";
  const next = rebase(edit, card({ assigneeId: "bob", editedBy: "bob" }));
  assert.equal(next.draft.assigneeId, "bob");
  assert.deepEqual(next.conflicts, {});
  assert.deepEqual(changes(next), { title: { from: "Draft", to: "Mine" } });
});

test("a touched field someone else changed is a conflict naming them", () => {
  const edit = startEdit(card());
  edit.draft.title = "Mine";
  const next = rebase(edit, card({ title: "Theirs", editedBy: "alice" }));
  assert.deepEqual(next.conflicts, { title: { theirs: "Theirs", by: "alice" } });
  assert.equal(next.draft.title, "Mine", "the draft is never overwritten");
  // A later change to another field doesn't re-attribute it.
  const later = rebase(next, card({ title: "Theirs", label: "x", editedBy: "bob" }));
  assert.deepEqual(later.conflicts, { title: { theirs: "Theirs", by: "alice" } });
});

test("keep mine sends my value from theirs; take theirs drops my change", () => {
  const edit = startEdit(card());
  edit.draft.title = "Mine";
  const conflicted = rebase(edit, card({ title: "Theirs", editedBy: "alice" }));

  assert.deepEqual(changes(resolve(conflicted, "title", "mine")), {
    title: { from: "Theirs", to: "Mine" },
  });
  const taken = resolve(conflicted, "title", "theirs");
  assert.equal(taken.draft.title, "Theirs");
  assert.deepEqual(changes(taken), {});
});

test("the same change on both sides, or a change undone, is not a conflict", () => {
  const edit = startEdit(card());
  edit.draft.title = "Same";
  assert.deepEqual(rebase(edit, card({ title: "Same" })).conflicts, {});

  const conflicted = rebase(edit, card({ title: "Other" }));
  assert.deepEqual(rebase(conflicted, card({ title: "Draft" })).conflicts, {});
});
