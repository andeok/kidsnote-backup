import { useEffect, useRef, useState, type FormEvent } from 'react';

import { api } from '../api/client';
import { koreanMessageForError } from '../api/errors';
import { buttonPrimary, ErrorBanner, Field, InfoBanner, inputClass } from './ui';

/** 백엔드 AuthService / SignupRequest 정책과 동일해야 합니다 (8~100자). */
export const PASSWORD_MIN_LENGTH = 8;
export const PASSWORD_MAX_LENGTH = 100;

/**
 * "비밀번호 변경" 카드: 로그인한 서비스 계정(users 테이블)의 비밀번호만 변경합니다.
 * 키즈노트 계정과는 무관합니다.
 *
 * 보안: 모든 입력란은 type="password"이며, 서버 요청 후에는 성공/실패와 무관하게
 * 비밀번호 입력 state를 즉시 ''로 비웁니다(평문 유지 금지). 언마운트 이후에는
 * mountedRef 가드로 state를 갱신하지 않습니다.
 */
export function PasswordChangeCard() {
  const [currentPassword, setCurrentPassword] = useState('');
  const [newPassword, setNewPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [info, setInfo] = useState('');
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const clearInputs = () => {
    setCurrentPassword('');
    setNewPassword('');
    setConfirmPassword('');
  };

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setError('');
    setInfo('');

    if (newPassword.length < PASSWORD_MIN_LENGTH || newPassword.length > PASSWORD_MAX_LENGTH) {
      setError(`새 비밀번호는 ${PASSWORD_MIN_LENGTH}자 이상 ${PASSWORD_MAX_LENGTH}자 이하로 입력해 주세요.`);
      return;
    }
    if (newPassword !== confirmPassword) {
      setError('새 비밀번호와 확인 값이 일치하지 않습니다.');
      return;
    }
    if (newPassword === currentPassword) {
      setError('새 비밀번호는 현재 비밀번호와 달라야 합니다.');
      return;
    }

    setBusy(true);
    try {
      await api.put<void>('/api/me/password', { currentPassword, newPassword });
      if (!mountedRef.current) return;
      clearInputs();
      setInfo('비밀번호가 변경되었습니다.');
    } catch (err) {
      if (!mountedRef.current) return;
      // 평문 유지 금지: 실패 시에도 입력란을 모두 비웁니다.
      clearInputs();
      setError(koreanMessageForError(err));
    } finally {
      if (mountedRef.current) setBusy(false);
    }
  };

  const canSubmit =
    !busy && currentPassword !== '' && newPassword !== '' && confirmPassword !== '';

  return (
    <section
      aria-label="비밀번호 변경"
      className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4"
    >
      <h2 className="text-base font-bold text-slate-900">비밀번호 변경</h2>
      <p className="text-xs leading-relaxed text-slate-500">
        이 서비스 로그인에 사용하는 비밀번호를 변경합니다. 키즈노트 계정 비밀번호와는 무관합니다.
      </p>

      {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
      {info && <InfoBanner message={info} />}

      <form className="flex flex-col gap-3" onSubmit={submit} noValidate>
        <Field label="현재 비밀번호" htmlFor="password-change-current">
          <input
            id="password-change-current"
            type="password"
            autoComplete="current-password"
            className={inputClass}
            value={currentPassword}
            onChange={(e) => setCurrentPassword(e.target.value)}
          />
        </Field>
        <Field
          label="새 비밀번호"
          htmlFor="password-change-new"
          hint={`${PASSWORD_MIN_LENGTH}자 이상 ${PASSWORD_MAX_LENGTH}자 이하로 입력해 주세요.`}
        >
          <input
            id="password-change-new"
            type="password"
            autoComplete="new-password"
            minLength={PASSWORD_MIN_LENGTH}
            maxLength={PASSWORD_MAX_LENGTH}
            className={inputClass}
            value={newPassword}
            onChange={(e) => setNewPassword(e.target.value)}
          />
        </Field>
        <Field label="새 비밀번호 확인" htmlFor="password-change-confirm">
          <input
            id="password-change-confirm"
            type="password"
            autoComplete="new-password"
            maxLength={PASSWORD_MAX_LENGTH}
            className={inputClass}
            value={confirmPassword}
            onChange={(e) => setConfirmPassword(e.target.value)}
          />
        </Field>
        <div>
          <button type="submit" className={buttonPrimary} disabled={!canSubmit}>
            {busy ? '변경 중...' : '비밀번호 변경'}
          </button>
        </div>
      </form>
    </section>
  );
}
