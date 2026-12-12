import { useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';

import { useAuth } from '../auth/AuthContext';
import { koreanMessageForError } from '../api/errors';
import { buttonPrimary, ErrorBanner, Field, inputClass } from '../components/ui';

const USERNAME_PATTERN = /^[A-Za-z0-9._-]+$/;

export function SignupPage() {
  const { signup } = useAuth();
  const navigate = useNavigate();

  const [inviteCode, setInviteCode] = useState('');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [passwordConfirm, setPasswordConfirm] = useState('');
  const [error, setError] = useState('');
  const [submitting, setSubmitting] = useState(false);

  const clearSecrets = () => {
    setPassword('');
    setPasswordConfirm('');
  };

  const onSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    if (!USERNAME_PATTERN.test(username) || username.length < 3 || username.length > 50) {
      setError('아이디는 3~50자의 영문, 숫자, ., _, - 만 사용할 수 있습니다.');
      return;
    }
    if (password.length < 8) {
      setError('비밀번호는 8자 이상이어야 합니다.');
      return;
    }
    if (password !== passwordConfirm) {
      setError('비밀번호가 일치하지 않습니다.');
      clearSecrets();
      return;
    }
    setSubmitting(true);
    try {
      await signup({ username, password, inviteCode: inviteCode.trim() });
      clearSecrets();
      navigate('/login', {
        replace: true,
        state: { notice: '회원가입이 완료되었습니다. 로그인해 주세요.' },
      });
    } catch (err) {
      clearSecrets();
      setError(koreanMessageForError(err));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="mx-auto flex min-h-dvh w-full max-w-md flex-col justify-center px-4 py-10">
      <h1 className="mb-1 text-center text-2xl font-bold text-slate-900">초대코드로 회원가입</h1>
      <p className="mb-6 text-center text-sm text-slate-500">관리자가 발급한 초대 코드가 필요합니다</p>

      <form onSubmit={onSubmit} className="flex flex-col gap-4" aria-label="회원가입 폼">
        {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
        <Field label="초대 코드" htmlFor="signup-invite">
          <input
            id="signup-invite"
            className={inputClass}
            type="text"
            autoComplete="off"
            value={inviteCode}
            onChange={(e) => setInviteCode(e.target.value)}
            required
          />
        </Field>
        <Field label="아이디" htmlFor="signup-username">
          <input
            id="signup-username"
            className={inputClass}
            type="text"
            autoComplete="off"
            value={username}
            onChange={(e) => setUsername(e.target.value)}
            required
          />
        </Field>
        <Field label="비밀번호 (8자 이상)" htmlFor="signup-password">
          <input
            id="signup-password"
            className={inputClass}
            type="password"
            autoComplete="new-password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            required
          />
        </Field>
        <Field label="비밀번호 확인" htmlFor="signup-password-confirm">
          <input
            id="signup-password-confirm"
            className={inputClass}
            type="password"
            autoComplete="new-password"
            value={passwordConfirm}
            onChange={(e) => setPasswordConfirm(e.target.value)}
            required
          />
        </Field>
        <button type="submit" className={buttonPrimary} disabled={submitting}>
          {submitting ? '가입 중…' : '회원가입'}
        </button>
      </form>
      <p className="mt-6 text-center text-sm text-slate-500">
        이미 계정이 있으신가요?{' '}
        <Link to="/login" className="font-semibold text-brand-600 underline">
          로그인
        </Link>
      </p>
    </div>
  );
}
