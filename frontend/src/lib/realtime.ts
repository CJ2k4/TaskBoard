"use client";

/**
 * The client half of M5: one STOMP-over-WebSocket connection per open board, feeding
 * `BoardEvent`s to the page. All the socket lifecycle — connect, authenticate, reconnect, tear
 * down — lives here so the board page only sees "here's an event" and "here's the connection
 * state".
 *
 * How auth works, and why it's not on the URL: the browser WebSocket API can't set headers on
 * the HTTP upgrade, so the handshake is anonymous (the backend permits `/ws/**`) and identity is
 * proved one frame later, on STOMP CONNECT, via an `Authorization: Bearer` native header. We
 * read the access token in `beforeConnect` — freshly, every (re)connect — rather than closing
 * over it, so a token refreshed mid-session is picked up automatically.
 *
 * The client never SENDs. Every write goes through the REST API; this socket is a one-way feed.
 *
 * Every board event carries a number (`seq`). `board-sync.ts` puts them in order; this hook
 * fetches whatever is missing. On every connect, the first included, it subscribes and then asks
 * for the events after the last one applied. That covers the moment between loading the board
 * and subscribing, and everything missed while disconnected, without reloading the board. Only
 * when the server no longer has them all (410) does it ask the page to reload.
 */

import { useEffect, useRef, useState } from "react";
import { Client, ReconnectionTimeMode, TickerStrategy } from "@stomp/stompjs";

import { useAuth } from "@/lib/auth-context";
import { ApiError } from "@/lib/api";
import type { BoardEvent } from "@/lib/board-events";
import { fromSnapshot, receive, type SyncState, type SyncStep } from "@/lib/board-sync";
import { getBoardEvents } from "@/lib/boards";

/** "connecting" before the first frame lands; "live" while subscribed; "offline" when dropped. */
export type ConnectionState = "connecting" | "live" | "offline";

const API_URL = process.env.NEXT_PUBLIC_API_URL ?? "";
// http(s)://host → ws(s)://host, then the STOMP endpoint. `replace` on the leading http covers
// both http→ws and https→wss.
const BROKER_URL = `${API_URL.replace(/^http/, "ws")}/ws`;

// Events from simultaneous writes can arrive a few milliseconds out of order. Wait this long for
// a missing one before fetching it.
const GAP_WAIT_MS = 1000;

export function useBoardEvents({
  boardId,
  seq,
  enabled,
  onEvent,
  onReload,
}: {
  boardId: string;
  /** The `seq` of the board the page loaded. Read when the connection starts. */
  seq: number;
  /** Only connect once the board has loaded — before that there's nothing to keep in sync. */
  enabled: boolean;
  /** Called with each event, exactly once and in order. */
  onEvent: (event: BoardEvent) => void;
  /** The missed events are no longer kept: reload the board and resolve to its `seq` (null on failure). */
  onReload: () => Promise<number | null>;
}): ConnectionState {
  const { getAccessToken, authFetch } = useAuth();
  const [state, setState] = useState<ConnectionState>("connecting");

  // The callbacks are fresh closures on every render. Holding them in refs — and depending only
  // on `boardId`/`enabled` below — means the socket is built once per board, not rebuilt on
  // every keystroke in a composer (which would drop and re-establish the connection each time).
  const onEventRef = useRef(onEvent);
  const onReloadRef = useRef(onReload);
  const seqRef = useRef(seq);
  const authFetchRef = useRef(authFetch);
  const getTokenRef = useRef(getAccessToken);
  useEffect(() => {
    onEventRef.current = onEvent;
    onReloadRef.current = onReload;
    seqRef.current = seq;
    authFetchRef.current = authFetch;
    getTokenRef.current = getAccessToken;
  });

  useEffect(() => {
    if (!enabled) return;

    let sync: SyncState = { lastSeq: seqRef.current, held: [] };
    let catchingUp = false;
    let stopped = false;
    let gapTimer: ReturnType<typeof setTimeout> | undefined;

    const deliver = (step: SyncStep) => {
      sync = step.sync;
      step.ready.forEach((event) => onEventRef.current(event));
      clearTimeout(gapTimer);
      if (step.gap) gapTimer = setTimeout(catchUp, GAP_WAIT_MS);
    };

    // Fetch every event after the last one applied. One at a time; a gap that's still open when
    // this finishes schedules the next try through `deliver`.
    async function catchUp() {
      if (catchingUp || stopped) return;
      catchingUp = true;
      try {
        const missed = await getBoardEvents(authFetchRef.current, boardId, sync.lastSeq);
        if (!stopped) deliver(receive(sync, missed));
      } catch (err) {
        if (err instanceof ApiError && err.status === 410) {
          const seq = await onReloadRef.current();
          if (seq !== null && !stopped) deliver(fromSnapshot(sync, seq));
        }
        // Anything else (offline, server waking up): the next connect or gap tries again.
      } finally {
        catchingUp = false;
      }
    }

    const client = new Client({
      brokerURL: BROKER_URL,
      // 1 s after a drop, doubling to at most 30 s, so a sleeping server isn't hammered.
      reconnectDelay: 1000,
      reconnectTimeMode: ReconnectionTimeMode.EXPONENTIAL,
      maxReconnectDelay: 30_000,
      // stompjs beats every 10 s by default and the server drops a client after three misses.
      // Chrome slows a hidden tab's timers to about once a minute; a Worker's timers keep pace.
      heartbeatStrategy: TickerStrategy.Worker,
      beforeConnect: () => {
        const token = getTokenRef.current();
        client.connectHeaders = token ? { Authorization: `Bearer ${token}` } : {};
      },
      onConnect: () => {
        setState("live");
        client.subscribe(`/topic/board/${boardId}`, (message) => {
          let event: BoardEvent;
          try {
            event = JSON.parse(message.body) as BoardEvent;
          } catch {
            return; // A frame we can't parse is not worth tearing the session down for.
          }
          deliver(receive(sync, [event]));
        });
        // Subscribed first, so nothing falls between the catch-up and the live feed.
        void catchUp();
      },
      onWebSocketClose: () => setState("offline"),
      onStompError: () => {
        // The backend answers a bad/expired CONNECT or SUBSCRIBE with an ERROR frame and closes.
        // Most often the 15-minute access token simply aged out: poke authFetch, which refreshes
        // transparently on a 401 (and, if the refresh token is dead too, clears the session so
        // <Protected> sends us to /login). stompjs then auto-reconnects and beforeConnect reads
        // the fresh token.
        authFetchRef.current("/api/me").catch(() => {});
        setState("offline");
      },
    });

    client.activate();
    return () => {
      stopped = true;
      clearTimeout(gapTimer);
      // deactivate() is idempotent and safe under StrictMode's dev double-mount: the throwaway
      // first client is torn down before the real one connects, so no duplicate subscriptions.
      client.deactivate();
    };
  }, [boardId, enabled]);

  return state;
}
