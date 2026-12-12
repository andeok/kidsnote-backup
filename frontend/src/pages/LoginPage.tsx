import { useState, type FormEvent } from 'react';
import { Link, useLocation, useNavigate } from 'react-router-dom';

import { useAuth } from '../auth/AuthContext';
import { koreanMessageForError } from '../api/errors';
import { buttonPrimary, ErrorBanner, Field, InfoBanner, inputClass } from '../components/ui';

export function LoginPage() {
  const { login } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const notice = (location.state as { notice?: string } | null)?.notice;

  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState('');
  const [submitting, setSubmitting] = useState(false);

  const onSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    setSubmitting(true);
    try {
      await login(username, password);
      // SECURITY: never keep the password in component state after submit.
      setPassword('');
      navigate('/', { replace: true });
    } catch (err) {
      setPassword('');
      setError(koreanMessageForError(err));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="mx-auto flex min-h-dvh w-full max-w-md flex-col justify-center px-4 py-10">
      <h1 className="mb-1 text-center text-2xl font-bold text-slate-900">키즈노트 자동 백업</h1>
      <p className="mb-6 text-center text-sm text-slate-500">서비스 계정으로 로그인하세요</p>

      {notice && <InfoBanner tone="green" message={notice} />}
      <form onSubmit={onSubmit} className="mt-4 flex flex-col gap-4" aria-label="로그인 폼">
        {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
        <Field label="아이디" htmlFor="login-username">
          <input
            id="login-username"
            className={inputClass}
            type="text"
            autoComplete="username"
            value={username}
            onChange={(e) => setUsername(e.target.value)}
            required
          />
        </Field>
        <Field label="비밀번호" htmlFor="login-password">
          <input
            id="login-password"
            className={inputClass}
            type="password"
            autoComplete="current-password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            required
          />
        </Field>
        <button type="submit" className={buttonPrimary} disabled={submitting}>
          {submitting ? '로그인 중…' : '로그인'}
        </button>
      </form>
      <p className="mt-6 text-center text-sm text-slate-500">
        초대 코드가 있으신가요?{' '}
        <Link to="/signup" className="font-semibold text-brand-600 underline">
          회원가입
        </Link>
      </p>
    </div>
  );
}
