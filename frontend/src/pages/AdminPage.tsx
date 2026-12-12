import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';

import { api, ApiError } from '../api/client';
import { koreanMessageForError } from '../api/errors';
import type { BatchStatusResponse, InviteCodeCreatedResponse, InviteCodeResponse } from '../api/types';
import { formatKst } from '../components/format';
import {
  buttonPrimary,
  buttonSecondary,
  buttonDanger,
  ErrorBanner,
  Field,
  InfoBanner,
  inputClass,
} from '../components/ui';

const PRESET_HOURS = [
  { label: '24시간', hours: 24 },
  { label: '72시간', hours: 72 },
  { label: '7일', hours: 168 },
];

const POLL_INTERVAL_MS = 2500;

/** One-click copy with a textarea + execCommand fallback. */
async function copyToClipboard(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // fall through to the legacy path
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(ta);
    return ok;
  } catch {
    return false;
  }
}

/** Status badge for a server-side invite code entry (used wins over expired). */
function inviteStatusBadge(item: InviteCodeResponse): { label: string; cls: string } {
  if (item.used) return { label: '사용 완료', cls: 'border-slate-300 bg-slate-200 text-slate-700' };
  if (item.expired) return { label: '만료됨', cls: 'border-amber-300 bg-amber-100 text-amber-800' };
  return { label: '사용 가능', cls: 'border-green-300 bg-green-100 text-green-800' };
}

export function AdminPage() {
  const [issued, setIssued] = useState<InviteCodeCreatedResponse[]>([]);
  const [customHours, setCustomHours] = useState('72');
  const [issuing, setIssuing] = useState(false);
  const [copied, setCopied] = useState(false);

  const [serverCodes, setServerCodes] = useState<InviteCodeResponse[]>([]);
  const [codesLoading, setCodesLoading] = useState(true);
  const [deletingId, setDeletingId] = useState<number | null>(null);

  const [batchStatus, setBatchStatus] = useState<BatchStatusResponse | null>(null);
  const [batchLoading, setBatchLoading] = useState(true);
  const [batchRunning, setBatchRunning] = useState(false);
  const [triggering, setTriggering] = useState(false);
  // Inline feedback inside the 수동 배치 실행 card: visible without scrolling
  // to the top-of-page banners on mobile.
  const [batchFeedback, setBatchFeedback] = useState<
    { kind: 'info' | 'success' | 'error'; text: string } | null
  >(null);
  // Optional KST since-date (YYYY-MM-DD) for a manual backfill batch run.
  const [batchSinceDate, setBatchSinceDate] = useState('');

  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const pollRef = useRef<ReturnType<typeof setInterval> | null>(null);
  // M-3: unmount guard + generation counter so no setState fires after unmount
  // and a stale poll callback can never touch state.
  const mountedRef = useRef(true);
  const pollGeneration = useRef(0);

  const loadStatus = useCallback(async () => {
    const status = await api.get<BatchStatusResponse>('/api/admin/batch/status');
    if (mountedRef.current) {
      setBatchStatus(status);
      setBatchRunning(status.running);
    }
    return status;
  }, []);

  // Server-side list of ALL issued invite codes (masked codes only — the
  // plaintext code is never returned by GET /api/admin/invite-codes).
  const loadInviteCodes = useCallback(async () => {
    const list = await api.get<InviteCodeResponse[]>('/api/admin/invite-codes');
    if (mountedRef.current) setServerCodes(list);
    return list;
  }, []);

  const refreshInviteCodes = useCallback(() => {
    return loadInviteCodes().catch((err) => {
      if (mountedRef.current) setError(koreanMessageForError(err));
    });
  }, [loadInviteCodes]);

  const stopPolling = useCallback(() => {
    pollGeneration.current += 1; // invalidate any in-flight poll callback
    if (pollRef.current !== null) {
      clearInterval(pollRef.current);
      pollRef.current = null;
    }
  }, []);

  const startPolling = useCallback(() => {
    stopPolling();
    const generation = pollGeneration.current;
    pollRef.current = setInterval(() => {
      if (!mountedRef.current || generation !== pollGeneration.current) return;
      void (async () => {
        try {
          const status = await api.get<BatchStatusResponse>('/api/admin/batch/status');
          if (!mountedRef.current || generation !== pollGeneration.current) return;
          setBatchStatus(status);
          setBatchRunning(status.running);
          if (!status.running) {
            // Batch finished — stop polling, clear stale top notice, and show the
            // outcome inline in the 수동 배치 실행 card (plus the last summary below).
            stopPolling();
            setNotice('');
            const sourcesFailed = status.lastSummary?.collection.sourcesFailed ?? 0;
            const deliveryFailed = status.lastSummary?.delivery.failed ?? 0;
            if (sourcesFailed > 0 || deliveryFailed > 0) {
              setBatchFeedback({
                kind: 'error',
                text: '백업 배치가 완료되었으나 일부 오류가 발생했습니다. 아래 실행 결과를 확인해 주세요.',
              });
            } else {
              setBatchFeedback({ kind: 'success', text: '백업 배치가 완료되었습니다.' });
            }
          }
        } catch (err) {
          // Polling error (401/403/5xx/network): stop polling and surface the error.
          if (!mountedRef.current || generation !== pollGeneration.current) return;
          stopPolling();
          setBatchRunning(false);
          setNotice('');
          const message = koreanMessageForError(err);
          setError(message);
          setBatchFeedback({ kind: 'error', text: message });
        }
      })();
    }, POLL_INTERVAL_MS);
  }, [stopPolling]);

  useEffect(() => {
    mountedRef.current = true;
    setBatchLoading(true);
    loadStatus()
      .then((status) => {
        // A batch still running from before a page reload must be tracked
        // automatically — start polling right away.
        if (mountedRef.current && status.running) {
          startPolling();
        }
      })
      .catch((err) => {
        if (mountedRef.current) setError(koreanMessageForError(err));
      })
      .finally(() => {
        if (mountedRef.current) setBatchLoading(false);
      });
    setCodesLoading(true);
    loadInviteCodes()
      .catch((err) => {
        if (mountedRef.current) setError(koreanMessageForError(err));
      })
      .finally(() => {
        if (mountedRef.current) setCodesLoading(false);
      });
    // Cleanup the polling timer on unmount and block late setState calls.
    return () => {
      mountedRef.current = false;
      stopPolling();
    };
  }, [loadStatus, loadInviteCodes, startPolling, stopPolling]);

  const issueInviteCode = async (hours: number) => {
    setError('');
    setNotice('');
    setCopied(false);
    setIssuing(true);
    try {
      const created = await api.post<InviteCodeCreatedResponse>('/api/admin/invite-codes', {
        expiresInHours: hours,
      });
      setIssued((list) => [created, ...list]);
      setNotice('초대 코드가 발급되었습니다.');
      // Reflect the new code in the server-side list below as well.
      await refreshInviteCodes();
    } catch (err) {
      setError(koreanMessageForError(err));
    } finally {
      setIssuing(false);
    }
  };

  // Revokes an UNUSED invite code. deletingId guards against double clicks;
  // used codes never render a delete button in the first place.
  const onDeleteInviteCode = async (id: number) => {
    if (deletingId !== null) return; // a delete is already in flight
    setError('');
    setNotice('');
    setDeletingId(id);
    try {
      await api.delete(`/api/admin/invite-codes/${id}`);
      if (!mountedRef.current) return;
      setNotice('초대 코드를 삭제했습니다.');
      await refreshInviteCodes();
    } catch (err) {
      if (mountedRef.current) setError(koreanMessageForError(err));
    } finally {
      if (mountedRef.current) setDeletingId(null);
    }
  };

  const onCustomSubmit = (e: FormEvent) => {
    e.preventDefault();
    const hours = Number(customHours);
    if (!Number.isInteger(hours) || hours < 1 || hours > 720) {
      setError('유효 시간은 1~720시간입니다. 다시 입력해 주세요.');
      return;
    }
    void issueInviteCode(hours);
  };

  const onCopy = async (code: string) => {
    const ok = await copyToClipboard(code);
    setCopied(ok);
    setNotice(ok ? '초대 코드가 클립보드에 복사되었습니다.' : '복사에 실패했습니다. 코드를 직접 선택해 복사해 주세요.');
  };

  const onTriggerBatch = async () => {
    setError('');
    setNotice('');
    setBatchFeedback(null);
    setTriggering(true);
    const sinceDate = batchSinceDate.trim();
    try {
      // Empty date -> legacy body-less POST (incremental backup); a set date
      // sends { sinceDate } so the backend backfills from that KST day 00:00.
      if (sinceDate) {
        await api.post<{ status: string }>('/api/admin/batch/run', { sinceDate });
      } else {
        await api.post<{ status: string }>('/api/admin/batch/run');
      }
      if (!mountedRef.current) return;
      setNotice('백업 배치가 시작되었습니다 (202 Accepted). 완료되면 결과가 표시됩니다.');
      setBatchRunning(true);
      setBatchFeedback({
        kind: 'info',
        text: '백업 배치가 시작되었습니다. 진행 상태를 확인하는 중입니다…',
      });
      startPolling();
    } catch (err) {
      if (!mountedRef.current) return;
      if (err instanceof ApiError && err.code === 'BATCH_ALREADY_RUNNING') {
        setNotice('이미 백업 배치가 실행 중입니다 (409). 상태를 폴링합니다.');
        setBatchRunning(true);
        setBatchFeedback({
          kind: 'info',
          text: '이미 백업 배치가 실행 중입니다. 진행 상태를 확인하는 중입니다…',
        });
        startPolling();
      } else {
        const message = koreanMessageForError(err);
        setError(message);
        setBatchFeedback({ kind: 'error', text: message });
      }
    } finally {
      if (mountedRef.current) {
        // Only restore the button state here: calling loadStatus() now would
        // overwrite batchRunning for runs that finish quickly or fail —
        // startPolling() keeps the status (and the inline feedback) fresh.
        setTriggering(false);
      }
    }
  };

  const summary = batchStatus?.lastSummary ?? null;
  const sourcesFailed = summary?.collection.sourcesFailed ?? 0;

  return (
    <div className="flex flex-col gap-4">
      <h1 className="text-xl font-bold text-slate-900">관리자 페이지</h1>

      {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
      {notice && <InfoBanner message={notice} />}

      <section aria-label="초대 코드 발급" className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4">
        <h2 className="text-base font-bold text-slate-900">초대 코드 발급</h2>
        <div className="flex flex-wrap gap-2">
          {PRESET_HOURS.map((preset) => (
            <button
              key={preset.hours}
              type="button"
              className={buttonSecondary}
              disabled={issuing}
              onClick={() => void issueInviteCode(preset.hours)}
            >
              {preset.label}
            </button>
          ))}
        </div>
        <form onSubmit={onCustomSubmit} className="flex items-end gap-2" aria-label="초대 코드 직접 발급 폼">
          <div className="flex-1">
            <Field label="직접 입력 (1~720시간)" htmlFor="invite-hours">
              <input
                id="invite-hours"
                className={inputClass}
                type="number"
                min={1}
                max={720}
                value={customHours}
                onChange={(e) => setCustomHours(e.target.value)}
                required
              />
            </Field>
          </div>
          <button type="submit" className={buttonPrimary} disabled={issuing}>
            {issuing ? '발급 중…' : '발급'}
          </button>
        </form>

        {issued.length > 0 && (
          <div className="flex flex-col gap-2" aria-label="이번 세션에 발급한 초대 코드">
            <h3 className="text-sm font-semibold text-slate-700">이번 세션 발급 내역</h3>
            {issued.map((item, idx) => (
              <div key={`${item.code}-${idx}`} className="flex items-center gap-2 rounded-lg bg-slate-50 p-2">
                <code className="min-w-0 flex-1 truncate text-sm font-semibold text-slate-900">{item.code}</code>
                <span className="shrink-0 text-xs text-slate-500">만료: {formatKst(item.expiresAt)}</span>
                <button
                  type="button"
                  className="min-h-11 shrink-0 rounded-lg border border-slate-300 bg-white px-3 text-sm font-semibold text-slate-700 hover:bg-slate-100"
                  onClick={() => void onCopy(item.code)}
                >
                  복사
                </button>
              </div>
            ))}
            {copied && <InfoBanner tone="green" message="클립보드에 복사되었습니다." />}
          </div>
        )}
      </section>

      <section
        aria-label="발급된 초대 코드 목록"
        className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4"
      >
        <div className="flex items-center justify-between gap-2">
          <h2 className="text-base font-bold text-slate-900">발급된 초대 코드 목록</h2>
          <button
            type="button"
            className={buttonSecondary}
            disabled={codesLoading || deletingId !== null}
            onClick={() => void refreshInviteCodes()}
          >
            새로고침
          </button>
        </div>

        {codesLoading && serverCodes.length === 0 ? (
          <p className="text-sm text-slate-500">목록을 불러오는 중…</p>
        ) : serverCodes.length === 0 ? (
          <p className="text-sm text-slate-500">발급된 초대 코드가 없습니다.</p>
        ) : (
          <ul className="flex flex-col gap-2">
            {serverCodes.map((item) => {
              const badge = inviteStatusBadge(item);
              return (
                <li key={item.id} className="flex flex-col gap-2 rounded-lg bg-slate-50 p-3">
                  <div className="flex items-center gap-2">
                    <code className="min-w-0 flex-1 truncate text-sm font-semibold text-slate-900">
                      {item.codeMasked}
                    </code>
                    <span
                      className={`inline-block shrink-0 rounded-full border px-2.5 py-1 text-xs font-semibold ${badge.cls}`}
                    >
                      {badge.label}
                    </span>
                  </div>
                  <div className="flex items-center justify-between gap-2">
                    <span className="text-xs text-slate-500">만료: {formatKst(item.expiresAt)}</span>
                    {!item.used && (
                      <button
                        type="button"
                        className={`${buttonDanger} shrink-0`}
                        disabled={deletingId !== null}
                        onClick={() => void onDeleteInviteCode(item.id)}
                      >
                        {deletingId === item.id ? '삭제 중…' : '삭제'}
                      </button>
                    )}
                  </div>
                </li>
              );
            })}
          </ul>
        )}
      </section>

      <section aria-label="수동 배치 실행" className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4">
        <div className="flex items-center justify-between">
          <h2 className="text-base font-bold text-slate-900">수동 배치 실행</h2>
          {batchLoading ? (
            <span className="text-sm text-slate-500">상태 확인 중…</span>
          ) : (
            <span
              role="status"
              className={`rounded-full px-3 py-1 text-xs font-semibold ${
                batchRunning ? 'bg-amber-100 text-amber-800' : 'bg-green-100 text-green-800'
              }`}
            >
              {batchRunning ? '실행 중' : '대기 중'}
            </span>
          )}
        </div>

        <div className="flex items-end gap-2">
          <div className="flex-1">
            <Field
              label="수집 시작일 (선택 · KST 기준)"
              htmlFor="batch-since-date"
              hint="비워두면 최근 게시물만 증분 백업합니다. 날짜를 지정하면 해당 날짜 00:00 이후의 알림장·앨범 사진을 모두 수집합니다."
            >
              <input
                id="batch-since-date"
                className={inputClass}
                type="date"
                value={batchSinceDate}
                onChange={(e) => setBatchSinceDate(e.target.value)}
              />
            </Field>
          </div>
          {batchSinceDate && (
            <button type="button" className={buttonSecondary} onClick={() => setBatchSinceDate('')}>
              초기화
            </button>
          )}
        </div>

        <button
          type="button"
          className={buttonPrimary}
          disabled={triggering || batchLoading}
          onClick={() => void onTriggerBatch()}
        >
          {triggering ? '실행 요청 중…' : '지금 백업 실행'}
        </button>

        {batchFeedback && (
          <div
            role="status"
            aria-live="polite"
            className={`rounded-lg border px-3 py-2 text-sm ${
              batchFeedback.kind === 'error'
                ? 'border-red-300 bg-red-50 text-red-800'
                : batchFeedback.kind === 'success'
                  ? 'border-green-300 bg-green-50 text-green-800'
                  : 'border-blue-300 bg-blue-50 text-blue-800'
            }`}
          >
            {batchFeedback.text}
          </div>
        )}

        {batchRunning && (
          <p className="flex items-center gap-2 text-sm text-amber-700" role="status">
            <span className="inline-block h-3 w-3 animate-spin rounded-full border-2 border-amber-300 border-t-amber-600" />
            배치가 실행 중입니다. 완료되면 자동으로 결과가 표시됩니다…
          </p>
        )}

        {summary && (
          <div aria-label="마지막 배치 실행 요약" className="flex flex-col gap-2 rounded-lg bg-slate-50 p-3 text-sm">
            <p className="font-semibold text-slate-800">
              마지막 실행 결과 ({formatKst(summary.startedAt)} ~ {formatKst(summary.finishedAt)})
            </p>
            <ul className="list-disc space-y-1 pl-5 text-slate-700">
              <li>
                수집: 연동 {summary.collection.sourcesVisited}개 방문, 사진 {summary.collection.photosCollected}장
                수집, 세션 만료 {summary.collection.sourcesExpired}개,{' '}
                <span className={sourcesFailed > 0 ? 'font-semibold text-red-600' : undefined}>
                  오류 {sourcesFailed}개
                </span>
              </li>
              <li>
                전송: 처리 {summary.delivery.processed}건, 성공 {summary.delivery.succeeded}건, 실패{' '}
                {summary.delivery.failed}건, 단락차단 {summary.delivery.skippedShortCircuited}건
              </li>
              <li>
                정리: 스테이징 파일 {summary.cleanup.stagingFilesDeleted}개 삭제, 강제 만료{' '}
                {summary.cleanup.photosForceExpired}건
              </li>
            </ul>
          </div>
        )}
      </section>
    </div>
  );
}
