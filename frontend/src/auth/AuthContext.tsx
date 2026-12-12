import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from 'react';
import { useNavigate } from 'react-router-dom';

import { api, ApiError, setUnauthorizedHandler } from '../api/client';
import type { AccountResponse, MeResponse, SignupRequest } from '../api/types';

export interface AuthState {
  user: MeResponse | null;
  loading: boolean;
  login: (username: string, password: string) => Promise<AccountResponse>;
  signup: (request: SignupRequest) => Promise<AccountResponse>;
  logout: () => Promise<void>;
  refreshMe: () => Promise<void>;
}

export const AuthContext = createContext<AuthState | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<MeResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const navigate = useNavigate();

  const refreshMe = useCallback(async () => {
    const me = await api.get<MeResponse>('/api/auth/me');
    setUser(me);
  }, []);

  useEffect(() => {
    // Any API 401 (expired session) clears the local user and sends the SPA
    // back to /login — the session cookie itself is httpOnly and untouched.
    setUnauthorizedHandler(() => {
      setUser(null);
      navigate('/login', { replace: true });
    });
    refreshMe()
      .catch((error) => {
        if (!(error instanceof ApiError && error.status === 401)) {
          // Not logged in (or transient error): treat as anonymous.
        }
        setUser(null);
      })
      .finally(() => setLoading(false));
    return () => setUnauthorizedHandler(null);
  }, [navigate, refreshMe]);

  const login = useCallback(
    async (username: string, password: string) => {
      const account = await api.post<AccountResponse>('/api/auth/login', { username, password });
      // Login rotates the XSRF-TOKEN cookie; the next mutation re-reads it.
      await refreshMe().catch(() => setUser({ ...account, hasAlertWebhook: false }));
      return account;
    },
    [refreshMe],
  );

  const signup = useCallback(async (request: SignupRequest) => {
    return api.post<AccountResponse>('/api/auth/signup', request);
  }, []);

  const logout = useCallback(async () => {
    try {
      await api.post<void>('/api/auth/logout');
    } finally {
      setUser(null);
      navigate('/login', { replace: true });
    }
  }, [navigate]);

  const value = useMemo<AuthState>(
    () => ({ user, loading, login, signup, logout, refreshMe }),
    [user, loading, login, signup, logout, refreshMe],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used inside <AuthProvider>');
  return ctx;
}
