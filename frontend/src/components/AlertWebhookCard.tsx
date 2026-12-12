import { useEffect, useRef, useState } from 'react';

import { api } from '../api/client';
import { koreanMessageForError } from '../api/errors';
import type {
  AlertProvider,
  AlertWebhookStatusResponse,
  AlertWebhookTestResponse,
} from '../api/types';
import {
  buttonDanger,
  buttonPrimary,
  buttonSecondary,
  ErrorBanner,
  Field,
  InfoBanner,
  inputClass,
} from './ui';

const PROVIDER_LABELS: Record<AlertProvider, string> = {
  DISCORD: 'Discord',
  SLACK: 'Slack',
  TELEGRAM: 'Telegram',
  GENERIC: '범용 웹훅',
};

export function providerLabel(provider: AlertProvider | null): string {
  return provider ? PROVIDER_LABELS[provider] : '범용 웹훅';
}

/**
 * "만료·오류 알림 설정" 카드: Discord / Slack / Telegram / 범용 웹훅 URL을
 * 등록해 두면 키즈노트 세션 만료나 백업 채널 오류 시 메신저로 알림을 받습니다.
 *
 * 보안: 웹훅 URL은 토큰을 포함하므로 입력란은 type="password" + autoComplete="off"
 * 이며, 저장(성공/실패 무관) 후 finally에서 입력 state를 즉시 ''로 비웁니다
 * (평문 유지 금지). 서버에는 AES-256-GCM으로 암호화되어 저장되고, 이 화면에는
 * URL 원문이 아닌 설정 여부와 provider만 표시됩니다.
 */
export function AlertWebhookCard() {
  const [status, setStatus] = useState<AlertWebhookStatusResponse | null>(null);
  const [webhookUrl, setWebhookUrl] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [info, setInfo] = useState('');
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    let cancelled = false;
    api
      .get<AlertWebhookStatusResponse>('/api/me/alert-webhook')
      .then((current) => {
        if (!cancelled) setStatus(current);
      })
      .catch((err) => {
        if (!cancelled) setError(koreanMessageForError(err));
      });
    return () => {
      cancelled = true;
      mountedRef.current = false;
    };
  }, []);

  const save = async () => {
    setBusy(true);
    setError('');
    setInfo('');
    try {
      const updated = await api.put<AlertWebhookStatusResponse>('/api/me/alert-webhook', {
        webhookUrl: webhookUrl.trim(),
      });
      if (!mountedRef.current) return;
      setStatus(updated);
      setInfo(
        updated.configured
          ? `${providerLabel(updated.provider)} 알림 웹훅이 저장되었습니다.`
          : '알림 웹훅이 해제되었습니다.',
      );
    } catch (err) {
      if (mountedRef.current) setError(koreanMessageForError(err));
    } finally {
      // 평문 유지 금지: 저장 시도 후 입력란을 무조건 즉시 비운다.
      if (mountedRef.current) {
        setWebhookUrl('');
        setBusy(false);
      }
    }
  };

  const testAlert = async () => {
    setBusy(true);
    setError('');
    setInfo('');
    try {
      const result = await api.post<AlertWebhookTestResponse>('/api/me/alert-webhook/test');
      if (!mountedRef.current) return;
      setInfo(`${providerLabel(result.provider)}(으)로 테스트 알림을 보냈습니다.`);
    } catch (err) {
      if (mountedRef.current) setError(koreanMessageForError(err));
    } finally {
      if (mountedRef.current) setBusy(false);
    }
  };

  const clear = async () => {
    setBusy(true);
    setError('');
    setInfo('');
    try {
      const updated = await api.put<AlertWebhookStatusResponse>('/api/me/alert-webhook', {
        webhookUrl: '',
      });
      if (!mountedRef.current) return;
      setStatus(updated);
      setInfo('알림 웹훅이 해제되었습니다.');
    } catch (err) {
      if (mountedRef.current) setError(koreanMessageForError(err));
    } finally {
      if (mountedRef.current) {
        setWebhookUrl('');
        setBusy(false);
      }
    }
  };

  return (
    <section
      aria-label="만료·오류 알림 설정"
      className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4"
    >
      <div className="flex items-center justify-between gap-2">
        <h2 className="text-base font-bold text-slate-900">만료·오류 알림 설정</h2>
        {status &&
          (status.configured ? (
            <span className="inline-block rounded-full border border-green-300 bg-green-100 px-2.5 py-1 text-xs font-semibold text-green-800">
              설정됨 · {providerLabel(status.provider)}
            </span>
          ) : (
            <span className="inline-block rounded-full border border-slate-300 bg-slate-100 px-2.5 py-1 text-xs font-semibold text-slate-600">
              미설정
            </span>
          ))}
      </div>

      <p className="text-xs leading-relaxed text-slate-500">
        키즈노트 세션이 만료되거나 백업 채널에 오류가 생기면 메신저로 알림을 보냅니다. Discord,
        Slack, Telegram 또는 범용 웹훅 URL을 지원합니다. 카카오톡은 영구 웹훅을 제공하지 않아
        Discord·Slack·Telegram 사용을 권장합니다.
      </p>

      {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
      {info && <InfoBanner message={info} />}

      <Field
        label="웹훅 URL"
        htmlFor="alert-webhook-url"
        hint="서버에는 암호화되어 저장되며, 저장 후 입력란은 즉시 비워집니다."
      >
        <input
          id="alert-webhook-url"
          type="password"
          autoComplete="off"
          inputMode="url"
          className={inputClass}
          placeholder="https://discord.com/api/webhooks/..."
          value={webhookUrl}
          onChange={(e) => setWebhookUrl(e.target.value)}
        />
      </Field>

      <div className="flex flex-wrap gap-2">
        <button
          type="button"
          className={buttonPrimary}
          disabled={busy || webhookUrl.trim() === ''}
          onClick={save}
        >
          저장
        </button>
        {status?.configured && (
          <button type="button" className={buttonSecondary} disabled={busy} onClick={testAlert}>
            테스트 알림 보내기
          </button>
        )}
        {status?.configured && (
          <button type="button" className={buttonDanger} disabled={busy} onClick={clear}>
            해제
          </button>
        )}
      </div>
    </section>
  );
}
