/**
 * Browser-side client for the Spring backend's auth API.
 *
 * Every call here runs in the browser: the JWT lives in client memory, so the component
 * that holds it is the one that must make the request. That's why the URL comes from
 * `NEXT_PUBLIC_API_URL` — a build-time substitution that ships to the client bundle, not a
 * runtime lookup, so changing it requires a rebuild rather than a restart.
 *
 * The backend must allow this cross-origin call: its `app.cors.allowed-origins` (read by
 * `auth/security/SecurityConfig.java`) has to name this app's exact origin — localhost:3000
 * in dev, the deployed URL in production.
 */

const API_URL = process.env.NEXT_PUBLIC_API_URL;

/** Public shape of a user, mirroring the backend's `UserResponse` DTO. */
export type User = {
  id: string;
  email: string;
  name: string;
  imageUrl: string | null;
  createdAt: string;
};

/**
 * Response of sign-in and refresh, mirroring the backend's `AuthResponse`. The refresh token is
 * not here: the server sets it as an httpOnly cookie that this code never sees.
 */
export type AuthResponse = {
  user: User;
  accessToken: string;
};

/** One invalid field, from the backend's validation error body. */
export type FieldError = { field: string; message: string };

/**
 * A failed API call, carrying enough of the backend's `ApiError` body for a form to
 * react: the HTTP `status` (e.g. 401 vs 409), a human `message`, and per-field errors
 * on a 400. A `status` of 0 means the request never reached the server (network down).
 */
export class ApiError extends Error {
  readonly status: number;
  readonly fieldErrors: FieldError[];
  /** On an edit conflict (409), the resource as it is now. */
  readonly current: unknown;

  constructor(status: number, message: string, fieldErrors: FieldError[] = [], current: unknown = null) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.fieldErrors = fieldErrors;
    this.current = current;
  }
}

/** The backend's standard error JSON (`common/dto/ApiError`). All fields optional here. */
type ApiErrorBody = {
  status?: number;
  message?: string;
  fieldErrors?: FieldError[];
  current?: unknown;
};

/**
 * A random id for this browser tab, sent with every request. The server copies it onto the board
 * event the request causes, so this tab can skip its own echo while the same user's other tabs
 * still apply it. Not a secret: the skip also requires the event's actorId to be ours.
 */
export const TAB_ID = Math.random().toString(36).slice(2) + Date.now().toString(36);

/**
 * Core fetch: sends JSON, parses JSON, and turns any non-2xx into a thrown {@link ApiError}
 * so callers only deal with success values plus one error type. A total network failure
 * (backend down) also becomes an `ApiError` with status 0 — never an unhandled rejection.
 */
export async function apiFetch<T>(path: string, options: RequestInit = {}): Promise<T> {
  if (!API_URL) {
    throw new ApiError(0, "NEXT_PUBLIC_API_URL is not set");
  }

  let res: Response;
  try {
    res = await fetch(`${API_URL}${path}`, {
      ...options,
      headers: { "Content-Type": "application/json", "X-Client-Id": TAB_ID, ...options.headers },
    });
  } catch {
    // DNS failure, connection refused, CORS rejection, etc. — no HTTP status exists.
    throw new ApiError(0, "Can't reach the server. Is the backend running?");
  }

  if (!res.ok) {
    // Best-effort parse of the standard error body; fall back to the status line.
    const body = (await res.json().catch(() => ({}))) as ApiErrorBody;
    throw new ApiError(
      res.status,
      body.message ?? `Request failed (HTTP ${res.status})`,
      body.fieldErrors ?? [],
      body.current ?? null,
    );
  }

  // 204 No Content or an empty body: nothing to parse.
  if (res.status === 204) {
    return undefined as T;
  }
  return (await res.json()) as T;
}

/** Typed wrappers for each auth endpoint. Sign-in is Google-only. */
export const authApi = {
  // These three send and receive the refresh cookie, hence `credentials: "include"`.

  /** Exchange a Google Sign-In ID token for an access token; the server sets the refresh cookie. */
  google: (idToken: string) =>
    apiFetch<AuthResponse>("/api/auth/google", {
      method: "POST",
      credentials: "include",
      body: JSON.stringify({ idToken }),
    }),

  /** Swap the refresh cookie for a new one plus a fresh access token. */
  refresh: () => apiFetch<AuthResponse>("/api/auth/refresh", { method: "POST", credentials: "include" }),

  /** End this session and clear the cookie (204 either way). */
  logout: () => apiFetch<void>("/api/auth/logout", { method: "POST", credentials: "include" }),

  me: (accessToken: string) =>
    apiFetch<User>("/api/me", {
      headers: { Authorization: `Bearer ${accessToken}` },
    }),
};
