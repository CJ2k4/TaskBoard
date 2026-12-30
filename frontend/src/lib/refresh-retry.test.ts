import { test } from "node:test";
import assert from "node:assert/strict";

import { ApiError } from "./api.ts";
import { refreshUntilAnswered } from "./refresh-retry.ts";

/** A refresh that fails with each given error in turn, then succeeds. */
function refreshFailing(...errors: unknown[]) {
  let calls = 0;
  const refresh = async () => {
    const err = errors[calls++];
    if (err) throw err;
    return "session";
  };
  return { refresh, calls: () => calls };
}

function recordWaits() {
  const waits: number[] = [];
  return { wait: async (ms: number) => void waits.push(ms), waits };
}

test("a refused refresh (401) ends the session at once", async () => {
  const { refresh, calls } = refreshFailing(new ApiError(401, "Invalid refresh token"));
  const { wait, waits } = recordWaits();
  await assert.rejects(refreshUntilAnswered(refresh, wait), (err: ApiError) => err.status === 401);
  assert.equal(calls(), 1);
  assert.deepEqual(waits, []);
});

test("no answer, a rate limit or a server error is retried until the server answers", async () => {
  const { refresh, calls } = refreshFailing(
    new ApiError(0, "Can't reach the server"),
    new ApiError(429, "Too many requests"),
    new ApiError(503, "Service unavailable"),
  );
  const { wait, waits } = recordWaits();
  assert.equal(await refreshUntilAnswered(refresh, wait), "session");
  assert.equal(calls(), 4);
  assert.deepEqual(waits, [1000, 2000, 4000]);
});

test("the wait between tries stops growing at 15 seconds", async () => {
  const blips = Array.from({ length: 6 }, () => new ApiError(0, "offline"));
  const { wait, waits } = recordWaits();
  await refreshUntilAnswered(refreshFailing(...blips).refresh, wait);
  assert.deepEqual(waits, [1000, 2000, 4000, 8000, 15000, 15000]);
});

test("any other refusal from the server is not retried", async () => {
  const { refresh, calls } = refreshFailing(new ApiError(403, "Forbidden"));
  await assert.rejects(refreshUntilAnswered(refresh, recordWaits().wait));
  assert.equal(calls(), 1);
});
