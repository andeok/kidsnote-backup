import type { ApiErrorResponse } from './types';

/**
 * Typed wrapper around fetch() for the /api/** JSON contract.
 *
 * Security rules (AGENTS.md section 3):
 * - every call uses `credentials: 'same-origin'` (session cookie);
 * - every state-changing request (POST/PUT/PATCH/DELETE) echoes the
 *   XSRF-TOKEN cookie value in the X-XSRF-TOKEN header;
 * - the cookie is re-read from document.cookie on EVERY mutation (login
 *   rotates the token, so a cached value would go stale);
 * - when no XSRF-TOKEN cookie exists yet, GET /api/auth/csrf is called first
 *   to make the backend issue one.
 *
 * Credentials hygiene: kidsnote passwords / Naver PATs are only ever sent in
 * request bodies over this client — never stored in localStorage,
 * sessionStorage, the URL or console output.
 */

export class ApiError extends Error {
  readonly status: number;
  readonly code: string;

  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
  }

  get isUnauthorized(): boolean {
    return this.status === 401;
  }
}

export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';

export interface ApiRequestOptions {
  method?: HttpMethod;
  body?: unknown;
}

/** Reads the CURRENT XSRF-TOKEN cookie value (never cached). */
export function readXsrfToken(): string | null {
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/);
  if (!match || match[1] === '') return null;
  try {
    return decodeURIComponent(match[1]);
  } catch {
    return match[1];
  }
}

let csrfWarmup: Promise<void> | null = null;

/** Ensures an XSRF-TOKEN cookie exists, calling GET /api/auth/csrf if needed. */
async function ensureCsrfToken(): Promise<void> {
  if (readXsrfToken()) return;
  if (!csrfWarmup) {
    csrfWarmup = (async () => {
      const res = await fetch('/api/auth/csrf', {
        method: 'GET',
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
      });
      if (!res.ok) {
        throw new ApiError(res.status, 'CSRF_UNAVAILABLE', 'Could not obtain a CSRF token');
      }
    })().finally(() => {
      csrfWarmup = null;
    });
  }
  await csrfWarmup;
}

/** 401 codes that represent external/credential errors, NOT service session expiry. */
const NON_SESSION_401_CODES = new Set(['AUTH_FAILED', 'KIDSNOTE_AUTH_FAILED']);

type UnauthorizedHandler = () => void;
let unauthorizedHandler: UnauthorizedHandler | null = null;

/** Registered by the auth provider: called when any API call answers 401. */
export function setUnauthorizedHandler(handler: UnauthorizedHandler | null): void {
  unauthorizedHandler = handler;
}

async function parseErrorBody(response: Response): Promise<ApiErrorResponse> {
  try {
    const parsed = (await response.json()) as Partial<ApiErrorResponse>;
    return {
      code: typeof parsed.code === 'string' ? parsed.code : 'UNKNOWN_ERROR',
      message: typeof parsed.message === 'string' ? parsed.message : `Request failed (${response.status})`,
    };
  } catch {
    return { code: 'UNKNOWN_ERROR', message: `Request failed (${response.status})` };
  }
}

/** Peeks at the error body without consuming it (clone), for the CSRF-retry decision. */
async function errorCodeOf(response: Response): Promise<string | null> {
  try {
    const parsed = (await response.clone().json()) as Partial<ApiErrorResponse>;
    return typeof parsed.code === 'string' ? parsed.code : null;
  } catch {
    return null;
  }
}

/** Forces a fresh XSRF-TOKEN cookie via GET /api/auth/csrf (ignores any existing cookie). */
async function forceCsrfRefresh(): Promise<void> {
  const res = await fetch('/api/auth/csrf', {
    method: 'GET',
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
  });
  if (!res.ok) {
    throw new ApiError(res.status, 'CSRF_UNAVAILABLE', 'Could not refresh the CSRF token');
  }
}

async function sendRequest(path: string, method: HttpMethod, options: ApiRequestOptions, isMutation: boolean): Promise<Response> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  let body: string | undefined;
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(options.body);
  }
  if (isMutation) {
    // Always re-read from the cookie: the backend rotates the token on login.
    const token = readXsrfToken();
    if (token) headers['X-XSRF-TOKEN'] = token;
  }
  return fetch(path, { method, headers, credentials: 'same-origin', body });
}

export async function apiFetch<T>(path: string, options: ApiRequestOptions = {}): Promise<T> {
  const method = options.method ?? 'GET';
  const isMutation = method !== 'GET';
  if (isMutation) {
    await ensureCsrfToken();
  }

  let response = await sendRequest(path, method, options, isMutation);

  // M-2: a mutation rejected with 403 CSRF_REJECTED (e.g. the token was rotated
  // right after login) gets EXACTLY ONE automatic refresh + retry — the linear
  // control flow below makes a retry loop impossible.
  if (isMutation && response.status === 403 && (await errorCodeOf(response)) === 'CSRF_REJECTED') {
    let refreshed = false;
    try {
      await forceCsrfRefresh();
      refreshed = true;
    } catch {
      // Refresh failed — fall through and report the original 403 below.
    }
    if (refreshed) {
      response = await sendRequest(path, method, options, isMutation);
    }
  }

  if (response.status === 401) {
    const parsed = await parseErrorBody(response);
    // Only service-session expiry (e.g. UNAUTHORIZED) should clear the logged-in
    // user and bounce to /login. External Kidsnote auth failures
    // (KIDSNOTE_AUTH_FAILED) and login credential failures (AUTH_FAILED) must
    // stay on the current page so the caller can show the error banner.
    if (
      unauthorizedHandler &&
      path !== '/api/auth/login' &&
      !NON_SESSION_401_CODES.has(parsed.code)
    ) {
      unauthorizedHandler();
    }
    throw new ApiError(401, parsed.code, parsed.message);
  }
  if (!response.ok) {
    const parsed = await parseErrorBody(response);
    throw new ApiError(response.status, parsed.code, parsed.message);
  }
  if (response.status === 204) return undefined as T;
  const text = await response.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

// ---------- endpoint helpers ----------

export const api = {
  get: <T>(path: string) => apiFetch<T>(path, { method: 'GET' }),
  post: <T>(path: string, body?: unknown) => apiFetch<T>(path, { method: 'POST', body }),
  put: <T>(path: string, body?: unknown) => apiFetch<T>(path, { method: 'PUT', body }),
  patch: <T>(path: string, body?: unknown) => apiFetch<T>(path, { method: 'PATCH', body }),
  delete: <T>(path: string) => apiFetch<T>(path, { method: 'DELETE' }),
};
