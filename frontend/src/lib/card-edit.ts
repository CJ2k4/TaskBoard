/**
 * An open card edit that survives other people's changes. The modal keeps, per field, the value
 * the user started from (`base`) and what the inputs hold (`draft`). A field is touched when they
 * differ. When the card changes underneath, untouched fields follow it and touched fields it
 * changed become conflicts the user resolves. Saving sends only touched fields, each with its
 * base, so the server can refuse a field someone else changed meanwhile. Pure: no React, no I/O.
 */

import type { Card } from "./boards.ts";

export const CARD_FIELDS = ["title", "label", "assigneeId", "description"] as const;
export type CardField = (typeof CARD_FIELDS)[number];

type Values = Record<CardField, string | null>;

/** Someone else changed a field the user is also editing. `by` is a user id, if known. */
export type FieldConflict = { theirs: string | null; by: string | null };

export type CardEdit = {
  base: Values;
  draft: Record<CardField, string>;
  conflicts: Partial<Record<CardField, FieldConflict>>;
};

/** The body of `PATCH /api/cards/{id}`. */
export type CardChanges = Partial<Record<CardField, { from: string | null; to: string | null }>>;

const valuesOf = (card: Card): Values => ({
  title: card.title,
  label: card.label,
  assigneeId: card.assigneeId,
  description: card.description,
});

/** What an input's text means once saved: trimmed, and empty means none. */
const stored = (text: string) => (text.trim() === "" ? null : text.trim());

const touched = (edit: CardEdit, field: CardField) => stored(edit.draft[field]) !== edit.base[field];

export function startEdit(card: Card): CardEdit {
  const base = valuesOf(card);
  const draft = { ...base } as Record<CardField, string>;
  for (const f of CARD_FIELDS) draft[f] = base[f] ?? "";
  return { base, draft, conflicts: {} };
}

/** Fold the card's latest version into an open edit. */
export function rebase(edit: CardEdit, card: Card): CardEdit {
  const theirs = valuesOf(card);
  const next: CardEdit = {
    base: { ...edit.base },
    draft: { ...edit.draft },
    conflicts: { ...edit.conflicts },
  };
  for (const f of CARD_FIELDS) {
    const value = theirs[f];
    if (value === edit.base[f]) {
      delete next.conflicts[f];
    } else if (!touched(edit, f)) {
      next.base[f] = value;
      next.draft[f] = value ?? "";
      delete next.conflicts[f];
    } else if (stored(edit.draft[f]) === value) {
      // They made the same change.
      next.base[f] = value;
      delete next.conflicts[f];
    } else {
      const prev = edit.conflicts[f];
      next.conflicts[f] = { theirs: value, by: prev?.theirs === value ? prev.by : (card.editedBy ?? null) };
    }
  }
  return next;
}

/** Settle a conflict. Either way the user now starts from their value, so the save won't conflict on it. */
export function resolve(edit: CardEdit, field: CardField, keep: "mine" | "theirs"): CardEdit {
  const conflict = edit.conflicts[field];
  if (!conflict) return edit;
  const conflicts = { ...edit.conflicts };
  delete conflicts[field];
  return {
    base: { ...edit.base, [field]: conflict.theirs },
    draft: keep === "theirs" ? { ...edit.draft, [field]: conflict.theirs ?? "" } : edit.draft,
    conflicts,
  };
}

/** The touched fields, as the save request. Empty when there's nothing to save. */
export function changes(edit: CardEdit): CardChanges {
  const out: CardChanges = {};
  for (const f of CARD_FIELDS) {
    if (touched(edit, f)) out[f] = { from: edit.base[f], to: stored(edit.draft[f]) };
  }
  return out;
}
