import { render } from '@testing-library/react';
import type { ReactNode } from 'react';
import { MemoryRouter } from 'react-router-dom';
import { vi } from 'vitest';

import { AuthContext, type AuthState } from '../auth/AuthContext';
import type { MeResponse } from '../api/types';

export const TEST_USER: MeResponse = {
  userId: 1,
  username: 'tester',
  role: 'USER',
  hasAlertWebhook: false,
};

export const TEST_ADMIN: MeResponse = {
  userId: 2,
  username: 'admin',
  role: 'ADMIN',
  hasAlertWebhook: false,
};

/** AuthContext provider with a preset user — no network involved. */
export function MockAuthProvider({
  user,
  children,
  overrides,
}: {
  user: MeResponse | null;
  children: ReactNode;
  overrides?: Partial<AuthState>;
}) {
  const value: AuthState = {
    user,
    loading: false,
    login: vi.fn(async () => ({ userId: 1, username: 'tester', role: 'USER' as const })),
    signup: vi.fn(async () => ({ userId: 1, username: 'tester', role: 'USER' as const })),
    logout: vi.fn(async () => {}),
    refreshMe: vi.fn(async () => {}),
    ...overrides,
  };
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function renderWithProviders(
  ui: ReactNode,
  { route = '/', user = TEST_USER }: { route?: string; user?: MeResponse | null } = {},
) {
  return render(
    <MemoryRouter initialEntries={[route]}>
      <MockAuthProvider user={user}>{ui}</MockAuthProvider>
    </MemoryRouter>,
  );
}

export interface MockReply {
  status: number;
  body?: unknown;
  headers?: Record<string, string>;
}

export type FetchHandler = (
  url: string,
  init: RequestInit,
) => MockReply | Promise<MockReply>;

/**
 * Stubs global fetch with a handler. Returns the mock so tests can inspect
 * calls (url, method, headers, credentials, body).
 */
export function stubFetch(handler: FetchHandler) {
  const fn = vi.fn(async (input: unknown, init?: RequestInit): Promise<Response> => {
    const url = typeof input === 'string' ? input : (input as Request).url;
    const reply = await handler(url, init ?? {});
    return new Response(reply.body === undefined ? null : JSON.stringify(reply.body), {
      status: reply.status,
      headers: { 'Content-Type': 'application/json', ...reply.headers },
    });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

/** Sets the XSRF-TOKEN cookie the way the backend would (JS-readable). */
export function setXsrfCookie(value: string) {
  document.cookie = `XSRF-TOKEN=${encodeURIComponent(value)}; path=/`;
}

export function jsonReply(body: unknown, status = 200): MockReply {
  return { status, body };
}

export function errorReply(code: string, status: number, message = 'error'): MockReply {
  return { status, body: { code, message } };
}
