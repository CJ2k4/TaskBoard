"use client";

/**
 * The client-side session: who's logged in, and the token used to prove it.
 *
 * Token strategy:
 *  - The **access token** lives only in memory (React state + a ref). It vanishes on
 *    reload, which is the point — a short-lived credential shouldn't linger on disk.
 *  - The **refresh token** is an httpOnly cookie the server sets on the API's own domain. No
 *    script here (or injected into the page) can read it; the browser sends it to
 *    `/api/auth/*` by itself, so a reload can still trade it for a fresh access token.
 *  - `localStorage` keeps only a "signed in" flag, which is not a secret. It decides whether a
 *    page load tries a refresh at all, so visitors who never signed in (the landing page) make
 *    no API call.
 *
 * The `status` field is a three-state machine, and the third state matters: on first load
 * we don't yet know if the refresh cookie is still valid, so we sit in `loading`
 * until the bootstrap call resolves. Without it, a protected page would briefly see
 * "no user" and wrongly bounce a logged-in user to /login.
 */

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";

import { ApiError, apiFetch, authApi, type User } from "@/lib/api";
import { isTransient, refreshUntilAnswered } from "@/lib/refresh-retry";

const SIGNED_IN_KEY = "taskboard.signedIn";
/** Where the refresh token lived before it moved to a cookie; removed on sight. */
const OLD_REFRESH_KEY = "taskboard.refreshToken";

type Status = "loading" | "authenticated" | "unauthenticated";

type AuthContextValue = {
  status: Status;
  user: User | null;
  /** Current access token, or null. Read this when making authenticated calls. */
  getAccessToken: () => string | null;
  /**
   * Make an authenticated API call. Attaches the access token, and on a 401 transparently
   * refreshes once and retries — so a token that expired mid-session doesn't surface as an
   * error to the caller. If the server refuses the refresh, the session is cleared and the error
   * rethrown (the route guard then redirects to /login); if it just couldn't answer, the session
   * stays and only the error is rethrown.
   */
  authFetch: <T>(path: string, init?: RequestInit) => Promise<T>;
  /** Sign in with a Google ID token (from Google Identity Services) — the only sign-in path. */
  loginWithGoogle: (idToken: string) => Promise<void>;
  logout: () => void;
};

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<Status>("loading");
  const [user, setUser] = useState<User | null>(null);
  // The access token is also held in a ref so callers can read the latest value
  // synchronously (not tied to a render), which authenticated fetches will want.
  const accessTokenRef = useRef<string | null>(null);

  /** Commit a fresh auth result: access token in memory, a "signed in" flag to storage. */
  const applySession = useCallback((accessToken: string, nextUser: User) => {
    accessTokenRef.current = accessToken;
    localStorage.setItem(SIGNED_IN_KEY, "1");
    setUser(nextUser);
    setStatus("authenticated");
  }, []);

  const clearSession = useCallback(() => {
    accessTokenRef.current = null;
    localStorage.removeItem(SIGNED_IN_KEY);
    setUser(null);
    setStatus("unauthenticated");
  }, []);

  // Bootstrap once on mount: if this browser signed in before, trade the refresh cookie for an
  // access token (the server rotates the cookie as it does). No answer, a 429 or a 5xx is retried
  // while the page shows "Signing you in…"; only the server refusing the cookie signs you out.
  // Never signed in resolves to null and lands in the same place as a refused refresh: logged out. Routing both paths through the
  // promise is what keeps the effect body itself free of synchronous state updates.
  useEffect(() => {
    let cancelled = false;
    localStorage.removeItem(OLD_REFRESH_KEY);
    Promise.resolve(localStorage.getItem(SIGNED_IN_KEY) ? refreshUntilAnswered(authApi.refresh) : null)
      .then((res) => {
        if (cancelled) return;
        if (res) applySession(res.accessToken, res.user);
        else clearSession();
      })
      .catch(() => {
        if (!cancelled) clearSession();
      });
    return () => {
      cancelled = true;
    };
  }, [applySession, clearSession]);

  const loginWithGoogle = useCallback(
    async (idToken: string) => {
      const res = await authApi.google(idToken);
      applySession(res.accessToken, res.user);
    },
    [applySession],
  );

  // Sign out here at once; ending the session on the server is best effort, so a network
  // failure still leaves this device signed out.
  const logout = useCallback(() => {
    authApi.logout().catch(() => {});
    clearSession();
  }, [clearSession]);

  const getAccessToken = useCallback(() => accessTokenRef.current, []);

  /** apiFetch, but with the current access token attached as a Bearer header. */
  const fetchWithToken = useCallback(
    <T,>(path: string, init: RequestInit): Promise<T> =>
      apiFetch<T>(path, {
        ...init,
        headers: {
          ...init.headers,
          Authorization: `Bearer ${accessTokenRef.current}`,
        },
      }),
    [],
  );

  const authFetch = useCallback(
    async <T,>(path: string, init: RequestInit = {}): Promise<T> => {
      try {
        return await fetchWithToken<T>(path, init);
      } catch (err) {
        // Only a 401 is worth a refresh attempt; anything else is the caller's to handle.
        if (!(err instanceof ApiError) || err.status !== 401) {
          throw err;
        }
        try {
          const res = await authApi.refresh();
          applySession(res.accessToken, res.user);
        } catch (refreshErr) {
          // A refused refresh is a real logout. A blip (no answer, 429, 5xx) keeps the session,
          // so the next call tries again; this call still fails with its own error.
          if (!isTransient(refreshErr)) clearSession();
          throw err;
        }
        // Retry once with the freshly minted access token.
        return fetchWithToken<T>(path, init);
      }
    },
    [fetchWithToken, applySession, clearSession],
  );

  return (
    <AuthContext.Provider
      value={{
        status,
        user,
        getAccessToken,
        authFetch,
        loginWithGoogle,
        logout,
      }}
    >
      {children}
    </AuthContext.Provider>
  );
}

/** Read the auth session. Throws if used outside <AuthProvider> (a wiring mistake). */
export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) {
    throw new Error("useAuth must be used within an <AuthProvider>");
  }
  return ctx;
}
