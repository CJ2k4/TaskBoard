/**
 * The real-time wire format (M5) and the pure reducer that folds an event into board state.
 *
 * Kept deliberately free of React: `applyBoardEvent` is a plain `BoardDetail → BoardDetail`
 * function, so the interesting logic (which column does this card belong in now? what order?)
 * can be reasoned about — and later tested — without a component in the way. The board page
 * calls it inside `setBoard`.
 *
 * The shapes mirror the backend's `realtime/dto/BoardEvent` and `board/dto/BoardEventType`.
 * `payload` is `unknown` for the same reason it's `Object` server-side: one event carries every
 * shape, and `type` is the discriminator that says how to read it.
 */

import type { BoardDetail, Card, Column } from "@/lib/boards";

export type BoardEventType =
  | "CARD_CREATED"
  | "CARD_UPDATED"
  | "CARD_MOVED"
  | "CARD_DELETED"
  | "CARD_RESTORED"
  | "COLUMN_CREATED"
  | "COLUMN_UPDATED"
  | "COLUMN_MOVED"
  | "COLUMN_DELETED"
  | "BOARD_UPDATED"
  | "BOARD_DELETED"
  | "MEMBER_ADDED"
  | "MEMBER_UPDATED"
  | "MEMBER_REMOVED"
  | "PRESENCE"
  | "CARDS_RESPACED"
  | "COLUMNS_RESPACED";

/** The payload of any `*_DELETED` event: just the id of the thing that's now gone. */
export type DeletedRef = { id: string };

/**
 * The payload of `BOARD_UPDATED`, mirroring the server's `BoardSummary`. Deliberately carries
 * no `myRole`: that's a fact about whoever asked, and a broadcast has no single asker.
 */
export type BoardSummary = {
  id: string;
  name: string;
  description: string | null;
  ownerId: string;
  createdAt: string;
  updatedAt: string;
};

/**
 * The payload of a `PRESENCE` event, mirroring the server's `PresenceViewer`: one entry per
 * person with the board open right now. Presence isn't board data — `applyBoardEvent` ignores it
 * (see below) and the board page keeps it in its own state — so it never enters `BoardDetail`.
 */
export type PresenceViewer = { userId: string; name: string };

/**
 * The payload of `CARDS_RESPACED` (a column's cards, `columnId` set) and `COLUMNS_RESPACED` (the
 * board's columns, `columnId` null), mirroring the server's `RespacedRanks`. The server ran out of
 * rank room and rewrote every rank in that container; this lists them all, already including the
 * card or column whose add or move caused it.
 */
export type RespacedRanks = { columnId: string | null; ranks: { id: string; rank: string }[] };

/** One message off `/topic/board/{boardId}`, mirroring the server's `BoardEvent`. */
export type BoardEvent = {
  type: BoardEventType;
  boardId: string;
  /** The board's event number, one higher than the previous event's. Null for PRESENCE and
   *  BOARD_DELETED. A jump means an event was missed. */
  seq: number | null;
  /** Who made the change. Equal to our own user id when this is the echo of our own write. Null for
   *  PRESENCE and the *_RESPACED events, which everyone applies, the actor included. */
  actorId: string | null;
  /** The browser tab that made the change (see `TAB_ID`). */
  clientId: string | null;
  at: string;
  payload: unknown;
};

/** Ascending by the server's LexoRank string — the one true order for cards and columns. */
function byRank<T extends { rank: string }>(a: T, b: T): number {
  return a.rank < b.rank ? -1 : a.rank > b.rank ? 1 : 0;
}

/** Drop a card (by id) from wherever it currently lives, across every column. */
function removeCardEverywhere(board: BoardDetail, cardId: string): BoardDetail {
  return {
    ...board,
    columns: board.columns.map((c) => ({
      ...c,
      cards: c.cards.filter((card) => card.id !== cardId),
    })),
  };
}

/**
 * Place a card into the column named by its own `columnId`, in rank order. Handles create,
 * edit, and cross-column move with one path: a move is just an update whose column changed, so
 * we first pull the card out of everywhere, then insert the fresh copy where it now belongs.
 *
 * If we don't have that column locally our snapshot is stale (a column created while our socket
 * was briefly down, say) — we drop the event rather than crash. The reconnect resync is what
 * heals a stale snapshot; guessing here would only paper over it.
 *
 * Exported because a restore from the bin needs exactly this and nothing else: the REST response
 * is a whole card carrying the server's rank, so putting it back is the same insert-and-re-sort
 * as any live event. Writing a second copy in the board page would be the version that drifts.
 */
export function upsertCard(board: BoardDetail, card: Card): BoardDetail {
  const without = removeCardEverywhere(board, card.id);
  const target = without.columns.find((c) => c.column.id === card.columnId);
  if (!target) return board;
  return {
    ...without,
    columns: without.columns.map((c) =>
      c.column.id === card.columnId
        ? { ...c, cards: [...c.cards, card].sort(byRank) }
        : c,
    ),
  };
}

/**
 * Upsert a column, keeping any cards we already hold for it. A `ColumnResponse` carries no
 * cards, so on an update/move we must not clobber the ones we have; on a create there are none
 * yet, which is correct. The whole columns list is re-sorted by rank afterward, so a move lands
 * in the right place.
 */
function upsertColumn(board: BoardDetail, column: Column): BoardDetail {
  const exists = board.columns.some((c) => c.column.id === column.id);
  const columns = exists
    ? board.columns.map((c) => (c.column.id === column.id ? { ...c, column } : c))
    : [...board.columns, { column, cards: [] }];
  return { ...board, columns: columns.sort((a, b) => byRank(a.column, b.column)) };
}

/** True when what we hold was changed after `incoming` was (moves and edits bump `updatedAt`). */
const isNewer = (held: { updatedAt: string }, incoming: { updatedAt: string }) =>
  Date.parse(held.updatedAt) > Date.parse(incoming.updatedAt);

/**
 * Settle a drag: put `card` where its `columnId` and rank say, either the server's reply to our
 * move or, on a cancel or failure, the copy we picked up. Skipped if the card is gone (binned
 * meanwhile) or a live event already showed a later change, such as a teammate's move that
 * committed after ours. Our reply can arrive after their event, and it must not win.
 */
export function settleCard(board: BoardDetail, card: Card): BoardDetail {
  const held = board.columns.flatMap((c) => c.cards).find((c) => c.id === card.id);
  return held === undefined || isNewer(held, card) ? board : upsertCard(board, card);
}

/** {@link settleCard} for a column drag. */
export function settleColumn(board: BoardDetail, column: Column): BoardDetail {
  const held = board.columns.find((c) => c.column.id === column.id)?.column;
  return held === undefined || isNewer(held, column) ? board : upsertColumn(board, column);
}

/**
 * Fold one event into the board. Pure: same board + event always yields the same result, and
 * the input is never mutated.
 *
 * Only the card and column events change the canvas — those are handled here (Pass A). The
 * board- and member-level events are returned unchanged for now (Pass B); returning the board
 * as-is means an unknown or not-yet-handled type is simply a no-op, never a throw.
 */
export function applyBoardEvent(board: BoardDetail, event: BoardEvent): BoardDetail {
  switch (event.type) {
    case "CARD_CREATED":
    case "CARD_UPDATED":
    case "CARD_MOVED":
    // A restore is an upsert like any other: the payload is the whole card at its new rank, so
    // the card reappears in its column with no special handling and no refetch.
    case "CARD_RESTORED":
      return upsertCard(board, event.payload as Card);
    // "Deleted" means "moved to the bin" — the card leaves the board either way, and the bin is
    // read from its own endpoint, so nothing here needs to know the difference.
    case "CARD_DELETED":
      return removeCardEverywhere(board, (event.payload as DeletedRef).id);
    case "COLUMN_CREATED":
    case "COLUMN_UPDATED":
    case "COLUMN_MOVED":
      return upsertColumn(board, event.payload as Column);
    case "COLUMN_DELETED":
      return {
        ...board,
        columns: board.columns.filter(
          (c) => c.column.id !== (event.payload as DeletedRef).id,
        ),
      };
    case "BOARD_UPDATED": {
      // A rename is universal — every viewer sees the same new name. Take only the board's own
      // fields; never touch `myRole` (per-caller, absent from the payload) or `columns`.
      const summary = event.payload as BoardSummary;
      return {
        ...board,
        name: summary.name,
        description: summary.description,
        updatedAt: summary.updatedAt,
      };
    }
    // Copy the new ranks and re-sort. Without this we'd keep the old long ranks and sort the next
    // card (which gets a new short rank) far from where the server put it.
    case "CARDS_RESPACED": {
      const { columnId, ranks } = event.payload as RespacedRanks;
      const fresh = new Map(ranks.map((r) => [r.id, r.rank]));
      return {
        ...board,
        columns: board.columns.map((c) =>
          c.column.id === columnId
            ? { ...c, cards: c.cards.map((card) => ({ ...card, rank: fresh.get(card.id) ?? card.rank })).sort(byRank) }
            : c,
        ),
      };
    }
    case "COLUMNS_RESPACED": {
      const fresh = new Map((event.payload as RespacedRanks).ranks.map((r) => [r.id, r.rank]));
      return {
        ...board,
        columns: board.columns
          .map((c) => ({ ...c, column: { ...c.column, rank: fresh.get(c.column.id) ?? c.column.rank } }))
          .sort((a, b) => byRank(a.column, b.column)),
      };
    }
    default:
      // BOARD_DELETED and MEMBER_* are identity- or navigation-dependent, and PRESENCE is live
      // socket state, not board data — the board page handles all of them where `user`/router/
      // presence state live. No-op here keeps them (and any unknown type) harmless in the pure
      // reducer.
      return board;
  }
}
