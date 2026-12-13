import { describe, expect, it, vi } from 'vitest';

import { ApiError, api, apiFetch, readXsrfToken, setUnauthorizedHandler } from './client';
import { errorReply, jsonReply, setXsrfCookie, stubFetch } from '../test/testUtils';

describe('api client (CSRF + credentials + errors)', () => {
  it('sends credentials: same-origin on every request', async () => {
    const fetchMock = stubFetch(() => jsonReply({ ok: true }));
    await api.get('/api/dashboard');
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const init = fetchMock.mock.calls[0][1] as RequestInit;
    expect(init.credentials).toBe('same-origin');
    expect((init.headers as Record<string, string>).Accept).toBe('application/json');
  });

  it('attaches X-XSRF-TOKEN from the cookie on mutations, without prefetch when cookie exists', async () => {
    setXsrfCookie('token-abc');
    const fetchMock = stubFetch(() => jsonReply({ ok: 1 }));
    await api.post('/api/sources', { label: 'x' });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('/api/sources');
    expect((init.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('token-abc');
    expect(init.credentials).toBe('same-origin');
    expect((init.headers as Record<string, string>)['Content-Type']).toBe('application/json');
  });

  it('calls GET /api/auth/csrf first when no XSRF-TOKEN cookie exists, then sends the new token', async () => {
    expect(readXsrfToken()).toBeNull();
    const fetchMock = stubFetch((url) => {
      if (url === '/api/auth/csrf') {
        // Simulate the backend issuing the cookie via Set-Cookie.
        setXsrfCookie('fresh-token');
        return jsonReply({ headerName: 'X-XSRF-TOKEN', parameterName: '_csrf', token: 'masked' });
      }
      return jsonReply({ ok: true });
    });
    await api.post('/api/targets', { label: 't' });
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(fetchMock.mock.calls[0][0]).toBe('/api/auth/csrf');
    expect((fetchMock.mock.calls[0][1] as RequestInit).method).toBe('GET');
    const [, init] = fetchMock.mock.calls[1] as [string, RequestInit];
    expect((init.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('fresh-token');
  });

  it('re-reads the cookie on every mutation (login rotates the token)', async () => {
    setXsrfCookie('v1');
    const fetchMock = stubFetch(() => jsonReply({ ok: 1 }));
    await api.post('/api/auth/login', { username: 'u', password: 'p' });
    expect((fetchMock.mock.calls[0][1] as RequestInit).headers).toMatchObject({ 'X-XSRF-TOKEN': 'v1' });
    // Backend rotated the cookie after login:
    setXsrfCookie('v2');
    await api.delete('/api/sources/1');
    expect((fetchMock.mock.calls[1][1] as RequestInit).headers).toMatchObject({ 'X-XSRF-TOKEN': 'v2' });
  });

  it('does NOT send X-XSRF-TOKEN on GET and does not prefetch CSRF for reads', async () => {
    const fetchMock = stubFetch(() => jsonReply([]));
    await api.get('/api/sources');
    const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect((init.headers as Record<string, string>)['X-XSRF-TOKEN']).toBeUndefined();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('parses the ApiErrorResponse code/message on failures', async () => {
    setXsrfCookie('tok');
    stubFetch(() => errorReply('CSRF_REJECTED', 403, 'A valid CSRF token is required for this request'));
    const err = (await api.post('/api/sources', {}).catch((e) => e)) as ApiError;
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(403);
    expect(err.code).toBe('CSRF_REJECTED');
    expect(err.message).toBe('A valid CSRF token is required for this request');
  });

  it('treats 401 as ApiError with the body code and invokes the unauthorized handler', async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    stubFetch(() => errorReply('UNAUTHORIZED', 401, 'Authentication is required'));
    const err = (await apiFetch('/api/dashboard').catch((e) => e)) as ApiError;
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(401);
    expect(err.code).toBe('UNAUTHORIZED');
    expect(err.isUnauthorized).toBe(true);
    expect(handler).toHaveBeenCalledTimes(1);
    setUnauthorizedHandler(null);
  });

  it('does not invoke the unauthorized handler for the login endpoint itself', async () => {
    setXsrfCookie('tok');
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    stubFetch(() => errorReply('AUTH_FAILED', 401, 'Invalid username or password'));
    const err = (await api.post('/api/auth/login', { username: 'u', password: 'wrong' }).catch((e) => e)) as ApiError;
    expect(err.code).toBe('AUTH_FAILED');
    expect(handler).not.toHaveBeenCalled();
    setUnauthorizedHandler(null);
  });

  it('does not invoke the unauthorized handler for external KIDSNOTE_AUTH_FAILED 401 errors', async () => {
    setXsrfCookie('tok');
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    stubFetch(() => errorReply('KIDSNOTE_AUTH_FAILED', 401, 'Kidsnote authentication failed'));
    const err = (await api
      .post('/api/sources/preview-children', { kidsnoteUsername: 'parent', kidsnotePassword: 'wrong' })
      .catch((e) => e)) as ApiError;
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(401);
    expect(err.code).toBe('KIDSNOTE_AUTH_FAILED');
    expect(handler).not.toHaveBeenCalled();
    setUnauthorizedHandler(null);
  });

  it('returns undefined for 204 No Content', async () => {
    setXsrfCookie('t');
    stubFetch(() => ({ status: 204 }));
    const result = await api.delete('/api/sources/1');
    expect(result).toBeUndefined();
  });

  it('serializes the request body as JSON', async () => {
    setXsrfCookie('t');
    const fetchMock = stubFetch(() => jsonReply({ sourceId: 1 }));
    await api.put('/api/subscriptions', { sourceId: 1, targetId: 2, enabled: true });
    const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(init.method).toBe('PUT');
    expect(init.body).toBe(JSON.stringify({ sourceId: 1, targetId: 2, enabled: true }));
  });

  it('refreshes the CSRF token once and retries the mutation on 403 CSRF_REJECTED', async () => {
    setXsrfCookie('stale-token');
    let mutationAttempts = 0;
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/auth/csrf') {
        // backend issues a rotated cookie
        setXsrfCookie('fresh-token');
        return jsonReply({ headerName: 'X-XSRF-TOKEN', parameterName: '_csrf', token: 'masked' });
      }
      if (url === '/api/sources' && init.method === 'POST') {
        mutationAttempts += 1;
        const header = (init.headers as Record<string, string>)['X-XSRF-TOKEN'];
        if (header === 'stale-token') return errorReply('CSRF_REJECTED', 403);
        return jsonReply({ ok: true }, 201); // fresh token accepted
      }
      return errorReply('NOT_FOUND', 404);
    });

    const result = await api.post('/api/sources', { label: 'x' });
    expect(result).toEqual({ ok: true });
    expect(mutationAttempts).toBe(2);
    expect(fetchMock.mock.calls.filter(([u]) => u === '/api/auth/csrf')).toHaveLength(1);
    const posts = fetchMock.mock.calls.filter(([u]) => u === '/api/sources');
    expect((posts[0][1] as RequestInit).headers).toMatchObject({ 'X-XSRF-TOKEN': 'stale-token' });
    expect((posts[1][1] as RequestInit).headers).toMatchObject({ 'X-XSRF-TOKEN': 'fresh-token' });
  });

  it('retries at most ONCE when the retried mutation is also CSRF_REJECTED (no loop)', async () => {
    setXsrfCookie('stale-token');
    let mutationAttempts = 0;
    const fetchMock = stubFetch((url) => {
      if (url === '/api/auth/csrf') {
        setXsrfCookie('fresh-token');
        return jsonReply({ headerName: 'X-XSRF-TOKEN', parameterName: '_csrf', token: 'masked' });
      }
      if (url === '/api/sources') {
        mutationAttempts += 1;
        return errorReply('CSRF_REJECTED', 403);
      }
      return errorReply('NOT_FOUND', 404);
    });

    const err = (await api.post('/api/sources', {}).catch((e) => e)) as ApiError;
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(403);
    expect(err.code).toBe('CSRF_REJECTED');
    expect(mutationAttempts).toBe(2); // initial + exactly one retry
    expect(fetchMock.mock.calls.filter(([u]) => u === '/api/auth/csrf')).toHaveLength(1);
  });

  it('does not CSRF-retry plain GET requests', async () => {
    const fetchMock = stubFetch(() => errorReply('CSRF_REJECTED', 403));
    const err = (await api.get('/api/sources').catch((e) => e)) as ApiError;
    expect(err.code).toBe('CSRF_REJECTED');
    expect(fetchMock).toHaveBeenCalledTimes(1); // no refresh, no retry for reads
  });
});
