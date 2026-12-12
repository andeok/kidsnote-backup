import { describe, expect, it } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';

import { LoginPage } from './LoginPage';
import { SignupPage } from './SignupPage';
import { App } from '../App';
import { AuthProvider } from '../auth/AuthContext';
import {
  MockAuthProvider,
  TEST_ADMIN,
  TEST_USER,
  errorReply,
  jsonReply,
  setXsrfCookie,
  stubFetch,
} from '../test/testUtils';
import type { MeResponse } from '../api/types';

/**
 * Login/signup pages run against the REAL AuthProvider so the api client
 * (fetch + CSRF) is exercised; /api/auth/me answers 401 (anonymous).
 */
function renderAuthRoutes(initialRoute: string) {
  return render(
    <MemoryRouter initialEntries={[initialRoute]}>
      <AuthProvider>
        <Routes>
          <Route path="/login" element={<LoginPage />} />
          <Route path="/signup" element={<SignupPage />} />
          <Route path="/" element={<div>HOME</div>} />
        </Routes>
      </AuthProvider>
    </MemoryRouter>,
  );
}

function renderApp(initialRoute: string, user: MeResponse | null) {
  return render(
    <MemoryRouter initialEntries={[initialRoute]}>
      <MockAuthProvider user={user}>
        <App />
      </MockAuthProvider>
    </MemoryRouter>,
  );
}

const ANON = (url: string) => {
  if (url === '/api/auth/me') return errorReply('UNAUTHORIZED', 401);
  return errorReply('NOT_FOUND', 404);
};

describe('LoginPage', () => {
  it('shows a Korean message for AUTH_FAILED (401) and sends CSRF header + credentials', async () => {
    setXsrfCookie('login-token');
    const fetchMock = stubFetch((url) => {
      if (url === '/api/auth/login') return errorReply('AUTH_FAILED', 401, 'Invalid username or password');
      return ANON(url);
    });
    renderAuthRoutes('/login');

    fireEvent.change(screen.getByLabelText('아이디'), { target: { value: 'user1' } });
    fireEvent.change(screen.getByLabelText('비밀번호'), { target: { value: 'wrong-pass' } });
    fireEvent.click(screen.getByRole('button', { name: '로그인' }));

    expect(await screen.findByRole('alert')).toHaveTextContent('아이디 또는 비밀번호가 올바르지 않습니다.');
    const loginCall = fetchMock.mock.calls.find(([url]) => url === '/api/auth/login');
    expect(loginCall).toBeDefined();
    const init = loginCall![1] as RequestInit;
    expect(init.method).toBe('POST');
    expect(init.credentials).toBe('same-origin');
    expect((init.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('login-token');
    expect(init.body).toBe(JSON.stringify({ username: 'user1', password: 'wrong-pass' }));
    // password state is wiped after the failed attempt
    expect((screen.getByLabelText('비밀번호') as HTMLInputElement).value).toBe('');
  });

  it('shows the CSRF_REJECTED message when the token is rejected', async () => {
    setXsrfCookie('stale');
    stubFetch((url) => {
      if (url === '/api/auth/login') {
        return errorReply('CSRF_REJECTED', 403, 'A valid CSRF token is required for this request');
      }
      return ANON(url);
    });
    renderAuthRoutes('/login');
    fireEvent.change(screen.getByLabelText('아이디'), { target: { value: 'user1' } });
    fireEvent.change(screen.getByLabelText('비밀번호'), { target: { value: 'some-pass-1' } });
    fireEvent.click(screen.getByRole('button', { name: '로그인' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('보안 토큰이 만료되었습니다');
  });

  it('navigates to / on successful login', async () => {
    setXsrfCookie('tok');
    stubFetch((url) => {
      if (url === '/api/auth/login') return jsonReply({ userId: 1, username: 'user1', role: 'USER' });
      if (url === '/api/auth/me') return jsonReply({ userId: 1, username: 'user1', role: 'USER', hasAlertWebhook: false });
      return ANON(url);
    });
    renderAuthRoutes('/login');
    fireEvent.change(screen.getByLabelText('아이디'), { target: { value: 'user1' } });
    fireEvent.change(screen.getByLabelText('비밀번호'), { target: { value: 'correct-pass' } });
    fireEvent.click(screen.getByRole('button', { name: '로그인' }));
    expect(await screen.findByText('HOME')).toBeInTheDocument();
  });
});

describe('SignupPage', () => {
  it('maps INVITE_CODE_UNAVAILABLE to a friendly Korean message', async () => {
    setXsrfCookie('tok');
    stubFetch((url) => {
      if (url === '/api/auth/signup') return errorReply('INVITE_CODE_UNAVAILABLE', 400, 'invite unavailable');
      return ANON(url);
    });
    renderAuthRoutes('/signup');
    fireEvent.change(screen.getByLabelText('초대 코드'), { target: { value: 'bad-code' } });
    fireEvent.change(screen.getByLabelText('아이디'), { target: { value: 'newuser' } });
    fireEvent.change(screen.getByLabelText('비밀번호 (8자 이상)'), { target: { value: 'password-1' } });
    fireEvent.change(screen.getByLabelText('비밀번호 확인'), { target: { value: 'password-1' } });
    fireEvent.click(screen.getByRole('button', { name: '회원가입' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('사용할 수 없거나 만료된 초대 코드입니다.');
  });

  it('maps USERNAME_TAKEN (409) to a friendly Korean message', async () => {
    setXsrfCookie('tok');
    stubFetch((url) => {
      if (url === '/api/auth/signup') return errorReply('USERNAME_TAKEN', 409, 'taken');
      return ANON(url);
    });
    renderAuthRoutes('/signup');
    fireEvent.change(screen.getByLabelText('초대 코드'), { target: { value: 'code' } });
    fireEvent.change(screen.getByLabelText('아이디'), { target: { value: 'taken' } });
    fireEvent.change(screen.getByLabelText('비밀번호 (8자 이상)'), { target: { value: 'password-1' } });
    fireEvent.change(screen.getByLabelText('비밀번호 확인'), { target: { value: 'password-1' } });
    fireEvent.click(screen.getByRole('button', { name: '회원가입' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('이미 사용 중인 아이디입니다');
  });

  it('rejects mismatched passwords client-side without calling the API', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url) => ANON(url));
    renderAuthRoutes('/signup');
    fireEvent.change(screen.getByLabelText('초대 코드'), { target: { value: 'code' } });
    fireEvent.change(screen.getByLabelText('아이디'), { target: { value: 'newuser' } });
    fireEvent.change(screen.getByLabelText('비밀번호 (8자 이상)'), { target: { value: 'password-1' } });
    fireEvent.change(screen.getByLabelText('비밀번호 확인'), { target: { value: 'password-2' } });
    fireEvent.click(screen.getByRole('button', { name: '회원가입' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('비밀번호가 일치하지 않습니다.');
    expect(fetchMock.mock.calls.some(([url]) => url === '/api/auth/signup')).toBe(false);
    // both password fields wiped
    expect((screen.getByLabelText('비밀번호 (8자 이상)') as HTMLInputElement).value).toBe('');
    expect((screen.getByLabelText('비밀번호 확인') as HTMLInputElement).value).toBe('');
  });

  it('navigates to /login with a notice after successful signup', async () => {
    setXsrfCookie('tok');
    stubFetch((url) => {
      if (url === '/api/auth/signup') return jsonReply({ userId: 9, username: 'newuser', role: 'USER' }, 201);
      return ANON(url);
    });
    renderAuthRoutes('/signup');
    fireEvent.change(screen.getByLabelText('초대 코드'), { target: { value: 'good-code' } });
    fireEvent.change(screen.getByLabelText('아이디'), { target: { value: 'newuser' } });
    fireEvent.change(screen.getByLabelText('비밀번호 (8자 이상)'), { target: { value: 'password-1' } });
    fireEvent.change(screen.getByLabelText('비밀번호 확인'), { target: { value: 'password-1' } });
    fireEvent.click(screen.getByRole('button', { name: '회원가입' }));
    expect(await screen.findByRole('button', { name: '로그인' })).toBeInTheDocument();
  });
});

describe('App routing guards', () => {
  it('redirects an already-authenticated user away from /login to /', async () => {
    stubFetch((url) => {
      if (url === '/api/dashboard') {
        return jsonReply({
          expiredSourcesCount: 0, authFailedTargetsCount: 0, quotaFullTargetsCount: 0,
          sourcesCount: 0, targetsCount: 0, recentPhotosCount: 0, lastCheckedAt: null,
          pendingJobs: 0, successJobs: 0, failedJobs: 0, expiredJobs: 0,
        });
      }
      if (url === '/api/targets') return jsonReply([]);
      return errorReply('UNAUTHORIZED', 401);
    });
    renderApp('/login', TEST_USER);
    expect((await screen.findAllByText('대시보드')).length).toBeGreaterThan(0);
  });

  it('redirects anonymous users from / to /login', async () => {
    stubFetch(() => errorReply('UNAUTHORIZED', 401));
    renderApp('/', null);
    expect(await screen.findByText('서비스 계정으로 로그인하세요')).toBeInTheDocument();
  });

  it('blocks non-admin users from /admin (redirect to /) and hides the admin tab', async () => {
    stubFetch((url) => {
      if (url === '/api/dashboard') {
        return jsonReply({
          expiredSourcesCount: 0, authFailedTargetsCount: 0, quotaFullTargetsCount: 0,
          sourcesCount: 1, targetsCount: 1, recentPhotosCount: 0, lastCheckedAt: null,
          pendingJobs: 0, successJobs: 0, failedJobs: 0, expiredJobs: 0,
        });
      }
      if (url === '/api/targets') return jsonReply([]);
      return errorReply('FORBIDDEN', 403);
    });
    renderApp('/admin', TEST_USER);
    // redirected to dashboard, admin page never rendered
    expect((await screen.findAllByText('대시보드')).length).toBeGreaterThan(0);
    expect(screen.queryByText('관리자 페이지')).not.toBeInTheDocument();
    // bottom nav has no admin tab for USER
    expect(screen.queryByRole('link', { name: '관리자' })).not.toBeInTheDocument();
  });

  it('shows the admin tab for ADMIN users', async () => {
    stubFetch((url) => {
      if (url === '/api/dashboard') {
        return jsonReply({
          expiredSourcesCount: 0, authFailedTargetsCount: 0, quotaFullTargetsCount: 0,
          sourcesCount: 1, targetsCount: 1, recentPhotosCount: 0, lastCheckedAt: null,
          pendingJobs: 0, successJobs: 0, failedJobs: 0, expiredJobs: 0,
        });
      }
      if (url === '/api/targets') return jsonReply([]);
      if (url === '/api/admin/batch/status') return jsonReply({ running: false, lastSummary: null });
      return errorReply('UNAUTHORIZED', 401);
    });
    renderApp('/admin', TEST_ADMIN);
    expect(await screen.findByText('관리자 페이지')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '관리자' })).toBeInTheDocument();
  });
});
