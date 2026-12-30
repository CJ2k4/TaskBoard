import type { ApiError } from "./api.ts";

const FIRST_WAIT_MS = 1000;
const MAX_WAIT_MS = 15_000;

/**
 * True for a failure that says nothing about the session: no answer (status 0), a timeout, a rate
 * limit, or a server error. Only an answer like 401 means the refresh cookie is no longer good.
 */
export function isTransient(err: unknown): boolean {
  const status = (err as Partial<ApiError> | null)?.status;
  return status === 0 || status === 408 || status === 429 || (typeof status === "number" && status >= 500);
}

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

/**
 * Call `refresh` until the server gives a real answer: its result, or its refusal (rethrown).
 * Transient failures wait 1 s, 2 s, 4 s … up to 15 s between tries. Retrying is safe because the
 * browser sends whatever cookie it holds now, and a token sent twice within 30 s is accepted.
 */
export async function refreshUntilAnswered<T>(
  refresh: () => Promise<T>,
  wait: (ms: number) => Promise<void> = sleep,
): Promise<T> {
  for (let delay = FIRST_WAIT_MS; ; delay = Math.min(delay * 2, MAX_WAIT_MS)) {
    try {
      return await refresh();
    } catch (err) {
      if (!isTransient(err)) throw err;
    }
    await wait(delay);
  }
}
