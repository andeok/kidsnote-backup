import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';

import { api } from '../api/client';
import { koreanMessageForError } from '../api/errors';
import {
  ZERO_CREDENTIAL_NOTICE,
  type LinkChildrenRequest,
  type PreviewChildrenResponse,
  type SourceResponse,
  type SourceStatus,
} from '../api/types';
import { formatKst } from '../components/format';
import {
  buttonPrimary,
  buttonSecondary,
  ConfirmButton,
  ErrorBanner,
  Field,
  InfoBanner,
  inputClass,
  Modal,
  Skeleton,
  Spinner,
  StatusBadge,
} from '../components/ui';

export function SourcesPage() {
  const [sources, setSources] = useState<SourceResponse[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  // New-source form state. The password lives here only until submit and is
  // wiped immediately afterwards (AGENTS.md 1.1 frontend hygiene).
  const [label, setLabel] = useState('');
  const [kidsnoteUsername, setKidsnoteUsername] = useState('');
  const [kidsnotePassword, setKidsnotePassword] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [reauthTarget, setReauthTarget] = useState<SourceResponse | null>(null);

  // Multi-child linking state (POST /api/sources/preview-children -> link-children).
  // The previewToken is one-time and owner-bound server-side; the kidsnote
  // sessionid never reaches the frontend.
  const [preview, setPreview] = useState<PreviewChildrenResponse | null>(null);
  const [checkedChildren, setCheckedChildren] = useState<Record<string, boolean>>({});
  const [childLabels, setChildLabels] = useState<Record<string, string>>({});
  const [previewing, setPreviewing] = useState(false);
  const [linking, setLinking] = useState(false);

  // Unmount guard: no setState may fire after the page is gone.
  const mountedRef = useRef(true);
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const load = useCallback(async () => {
    const list = await api.get<SourceResponse[]>('/api/sources');
    setSources(list);
  }, []);

  useEffect(() => {
    setLoading(true);
    load()
      .catch((err) => setError(koreanMessageForError(err)))
      .finally(() => setLoading(false));
  }, [load]);

  const onCreate = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    setNotice('');
    setSubmitting(true);
    try {
      await api.post<SourceResponse>('/api/sources', {
        label: label.trim(),
        kidsnoteUsername: kidsnoteUsername.trim(),
        kidsnotePassword,
      });
      setNotice('키즈노트 연동이 추가되었습니다.');
      setLabel('');
      setKidsnoteUsername('');
      await load();
    } catch (err) {
      setError(koreanMessageForError(err));
    } finally {
      // Always wipe the password from state right after the submit attempt,
      // success or failure (AGENTS.md zero-credential frontend hygiene).
      setKidsnotePassword('');
      setSubmitting(false);
    }
  };

  /**
   * Multi-child step 1: fetch the linked children of the entered kidsnote
   * account. The credentials are wiped from state in `finally` immediately
   * after the request, success or failure (AGENTS.md 1.1 frontend hygiene).
   */
  const onPreviewChildren = async () => {
    setError('');
    setNotice('');
    if (!kidsnoteUsername.trim() || !kidsnotePassword) {
      setError('키즈노트 아이디와 비밀번호를 입력해 주세요.');
      return;
    }
    setPreviewing(true);
    try {
      const result = await api.post<PreviewChildrenResponse>('/api/sources/preview-children', {
        kidsnoteUsername: kidsnoteUsername.trim(),
        kidsnotePassword,
      });
      if (!mountedRef.current) return;
      const initialChecked: Record<string, boolean> = {};
      const initialLabels: Record<string, string> = {};
      for (const child of result.children) {
        initialChecked[child.childId] = true;
        initialLabels[child.childId] = '';
      }
      setPreview(result);
      setCheckedChildren(initialChecked);
      setChildLabels(initialLabels);
      setNotice('연결된 자녀 목록을 가져왔습니다. 연동할 자녀를 선택해 주세요.');
    } catch (err) {
      if (mountedRef.current) setError(koreanMessageForError(err));
    } finally {
      // Always wipe the credentials right after the submit attempt.
      setKidsnoteUsername('');
      setKidsnotePassword('');
      if (mountedRef.current) setPreviewing(false);
    }
  };

  /** Multi-child step 2: register the selected children (one-time previewToken). */
  const onLinkChildren = async () => {
    if (!preview) return;
    const selected = preview.children.filter((child) => checkedChildren[child.childId]);
    if (selected.length === 0) {
      setError('연동할 자녀를 1명 이상 선택해 주세요.');
      return;
    }
    setError('');
    setNotice('');
    setLinking(true);
    try {
      const request: LinkChildrenRequest = {
        previewToken: preview.previewToken,
        children: selected.map((child) => ({
          childId: child.childId,
          label: (childLabels[child.childId] ?? '').trim(),
        })),
      };
      const created = await api.post<SourceResponse[]>('/api/sources/link-children', request);
      if (!mountedRef.current) return;
      setNotice(`${created.length}명의 아이 연동이 완료되었습니다.`);
      setPreview(null);
      setCheckedChildren({});
      setChildLabels({});
      await load();
    } catch (err) {
      if (mountedRef.current) setError(koreanMessageForError(err));
    } finally {
      if (mountedRef.current) setLinking(false);
    }
  };

  const selectedCount = preview ? preview.children.filter((child) => checkedChildren[child.childId]).length : 0;

  const onToggleStatus = async (source: SourceResponse) => {
    const next: SourceStatus = source.status === 'ACTIVE' ? 'PAUSED' : 'ACTIVE';
    setBusyId(source.sourceId);
    setError('');
    try {
      await api.patch<SourceResponse>(`/api/sources/${source.sourceId}/status`, { status: next });
      await load();
    } catch (err) {
      setError(koreanMessageForError(err));
    } finally {
      setBusyId(null);
    }
  };

  const onDelete = async (source: SourceResponse) => {
    setBusyId(source.sourceId);
    setError('');
    try {
      await api.delete<void>(`/api/sources/${source.sourceId}`);
      await load();
    } catch (err) {
      setError(koreanMessageForError(err));
    } finally {
      setBusyId(null);
    }
  };

  return (
    <div className="flex flex-col gap-4">
      <h1 className="text-xl font-bold text-slate-900">키즈노트 연동 관리</h1>

      <p
        role="note"
        className="rounded-lg border border-brand-200 bg-brand-50 px-4 py-3 text-sm font-medium text-brand-800"
      >
        {ZERO_CREDENTIAL_NOTICE}
      </p>

      {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
      {notice && <InfoBanner message={notice} />}

      <form
        onSubmit={onCreate}
        aria-label="새 키즈노트 연동 추가 폼"
        className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4"
      >
        <h2 className="text-base font-bold text-slate-900">새 연동 추가</h2>
        <Field label="연동 이름" htmlFor="source-label">
          <input
            id="source-label"
            className={inputClass}
            type="text"
            placeholder="예: 우리 아이"
            value={label}
            onChange={(e) => setLabel(e.target.value)}
            required
          />
        </Field>
        <Field label="키즈노트 아이디" htmlFor="source-username">
          <input
            id="source-username"
            className={inputClass}
            type="text"
            autoComplete="off"
            value={kidsnoteUsername}
            onChange={(e) => setKidsnoteUsername(e.target.value)}
            required
          />
        </Field>
        <Field label="키즈노트 비밀번호" htmlFor="source-password" hint={ZERO_CREDENTIAL_NOTICE}>
          <input
            id="source-password"
            className={inputClass}
            type="password"
            autoComplete="off"
            value={kidsnotePassword}
            onChange={(e) => setKidsnotePassword(e.target.value)}
            required
          />
        </Field>
        <div className="flex flex-col gap-2">
          <button type="submit" className={buttonPrimary} disabled={submitting}>
            {submitting ? '연동 중…' : '연동 추가'}
          </button>
          <button
            type="button"
            className={buttonSecondary}
            disabled={submitting || previewing}
            onClick={() => void onPreviewChildren()}
          >
            {previewing ? '조회 중…' : '자녀 목록 조회 (다자녀 선택)'}
          </button>
        </div>
      </form>

      {preview && (
        <section
          aria-label="자녀 선택 연동"
          className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4"
        >
          <h2 className="text-base font-bold text-slate-900">연동할 자녀 선택</h2>
          <p className="text-xs text-slate-500">
            계정에 연결된 자녀 {preview.children.length}명 — 연동할 자녀를 선택하고, 필요하면 표시 이름을 적어
            주세요.
          </p>
          <ul className="flex flex-col gap-3">
            {preview.children.map((child) => {
              const checkboxId = `preview-child-${child.childId}`;
              const subtitle = [child.centerName, child.className].filter(Boolean).join(' · ');
              const displayName = child.name || '이름 없음';
              return (
                <li
                  key={child.childId}
                  className="flex flex-col gap-2 rounded-lg border border-slate-200 bg-slate-50 p-3"
                >
                  <label
                    htmlFor={checkboxId}
                    className="flex min-h-11 cursor-pointer items-center gap-2 text-sm font-medium text-slate-800"
                  >
                    <input
                      id={checkboxId}
                      type="checkbox"
                      className="h-5 w-5 shrink-0"
                      checked={Boolean(checkedChildren[child.childId])}
                      onChange={(e) =>
                        setCheckedChildren((prev) => ({ ...prev, [child.childId]: e.target.checked }))
                      }
                    />
                    <span>
                      {displayName}
                      {subtitle && <span className="text-xs text-slate-500"> ({subtitle})</span>}
                    </span>
                  </label>
                  <input
                    className={inputClass}
                    type="text"
                    maxLength={60}
                    aria-label={`${displayName} 표시 이름`}
                    placeholder={child.name || '표시 이름 (선택)'}
                    value={childLabels[child.childId] ?? ''}
                    onChange={(e) =>
                      setChildLabels((prev) => ({ ...prev, [child.childId]: e.target.value }))
                    }
                  />
                </li>
              );
            })}
          </ul>
          <div className="flex gap-2">
            <button
              type="button"
              className={buttonSecondary + ' flex-1'}
              onClick={() => {
                setPreview(null);
                setCheckedChildren({});
                setChildLabels({});
              }}
            >
              취소
            </button>
            <button
              type="button"
              className={buttonPrimary + ' flex-1'}
              disabled={linking || selectedCount === 0}
              onClick={() => void onLinkChildren()}
            >
              {linking ? '연동 중…' : '선택한 아이 연동'}
            </button>
          </div>
        </section>
      )}

      <section aria-label="연동 목록" className="flex flex-col gap-3">
        <h2 className="text-base font-bold text-slate-900">내 연동 목록</h2>
        {loading ? (
          <>
            <Spinner />
            <Skeleton className="h-24 w-full" />
          </>
        ) : sources.length === 0 ? (
          <p className="rounded-xl border border-dashed border-slate-300 bg-white p-4 text-sm text-slate-500">
            아직 연동된 키즈노트 계정이 없습니다. 위 폼에서 연동을 추가하세요.
          </p>
        ) : (
          sources.map((source) => (
            <div
              key={source.sourceId}
              className="flex flex-col gap-2 rounded-xl border border-slate-200 bg-white p-4"
            >
              <div className="flex items-center justify-between gap-2">
                <p className="truncate font-semibold text-slate-900">{source.label}</p>
                <StatusBadge status={source.status} />
              </div>
              <p className="text-xs text-slate-500">마지막 확인: {formatKst(source.lastCheckedAt)}</p>
              <div className="flex flex-wrap gap-2">
                {source.status === 'EXPIRED' ? (
                  <>
                    <button
                      type="button"
                      className="min-h-11 rounded-lg bg-slate-200 px-4 py-2 text-sm font-semibold text-slate-400"
                      disabled
                      aria-disabled="true"
                      title="세션이 만료되어 상태를 변경할 수 없습니다"
                    >
                      일시정지/재개 불가
                    </button>
                    <button
                      type="button"
                      className="min-h-11 rounded-lg bg-red-600 px-4 py-2 text-sm font-semibold text-white hover:bg-red-700 disabled:opacity-50"
                      disabled={busyId === source.sourceId}
                      onClick={() => setReauthTarget(source)}
                    >
                      재인증 필요
                    </button>
                  </>
                ) : (
                  <button
                    type="button"
                    className={buttonSecondary}
                    disabled={busyId === source.sourceId}
                    onClick={() => void onToggleStatus(source)}
                  >
                    {source.status === 'ACTIVE' ? '일시정지' : '재개'}
                  </button>
                )}
                <ConfirmButton
                  label="삭제"
                  disabled={busyId === source.sourceId}
                  onConfirm={() => void onDelete(source)}
                />
              </div>
              {source.status === 'ACTIVE' && <ManualBackupPanel source={source} />}
            </div>
          ))
        )}
      </section>

      {reauthTarget && (
        <ReauthModal
          source={reauthTarget}
          onClose={() => setReauthTarget(null)}
          onSuccess={async () => {
            setReauthTarget(null);
            setNotice('세션이 재발급되었습니다.');
            await load();
          }}
          onError={(message) => setError(message)}
        />
      )}
    </div>
  );
}

/**
 * Per-source manual backup panel (POST /api/sources/{sourceId}/backup), shown
 * inside every ACTIVE source card. Collapsed behind a "수동 백업" toggle so the
 * card stays clean on mobile; the outcome is shown inline inside the card
 * (never only in the top-of-page banner).
 */
function ManualBackupPanel({ source }: { source: SourceResponse }) {
  const [open, setOpen] = useState(false);
  const [sinceDate, setSinceDate] = useState('');
  const [running, setRunning] = useState(false);
  const [feedback, setFeedback] = useState<{ kind: 'info' | 'error'; text: string } | null>(null);
  // Unmount guard: no setState may fire after the panel is gone.
  const mountedRef = useRef(true);
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const sinceId = `manual-since-${source.sourceId}`;
  const panelId = `manual-backup-panel-${source.sourceId}`;

  const onRun = async () => {
    setFeedback(null);
    setRunning(true);
    const trimmed = sinceDate.trim();
    try {
      // Empty date -> body-less POST (incremental backup of recent posts only);
      // a set date sends { sinceDate } so the backend backfills from that KST day 00:00.
      if (trimmed) {
        await api.post<{ status: string }>(`/api/sources/${source.sourceId}/backup`, { sinceDate: trimmed });
      } else {
        await api.post<{ status: string }>(`/api/sources/${source.sourceId}/backup`);
      }
      if (!mountedRef.current) return;
      setFeedback({
        kind: 'info',
        text: '백업이 시작되었습니다. 완료되면 대시보드와 알림 웹훅으로 확인하실 수 있습니다.',
      });
    } catch (err) {
      if (!mountedRef.current) return;
      setFeedback({ kind: 'error', text: koreanMessageForError(err) });
    } finally {
      if (mountedRef.current) setRunning(false);
    }
  };

  return (
    <div className="flex flex-col gap-2 rounded-lg border border-slate-200 bg-slate-50 p-3">
      <button
        type="button"
        className={`${buttonSecondary} w-full`}
        aria-expanded={open}
        aria-controls={panelId}
        onClick={() => setOpen((prev) => !prev)}
      >
        수동 백업
      </button>
      {open && (
        <div id={panelId} className="flex flex-col gap-2">
          <div className="flex items-end gap-2">
            <div className="flex-1">
              <Field
                label="수집 시작일 (선택 · KST 기준)"
                htmlFor={sinceId}
                hint="비워두면 최근 게시물만 증분 백업합니다."
              >
                <input
                  id={sinceId}
                  className={inputClass}
                  type="date"
                  value={sinceDate}
                  onChange={(e) => setSinceDate(e.target.value)}
                />
              </Field>
            </div>
            {sinceDate && (
              <button type="button" className={buttonSecondary} onClick={() => setSinceDate('')}>
                초기화
              </button>
            )}
          </div>
          <button type="button" className={buttonPrimary} disabled={running} onClick={() => void onRun()}>
            {running ? '실행 요청 중…' : '지금 백업 실행'}
          </button>
          {feedback && (
            <div
              role={feedback.kind === 'error' ? 'alert' : 'status'}
              aria-live="polite"
              className={`rounded-lg border px-3 py-2 text-sm ${
                feedback.kind === 'error'
                  ? 'border-red-300 bg-red-50 text-red-800'
                  : 'border-blue-300 bg-blue-50 text-blue-800'
              }`}
            >
              {feedback.text}
            </div>
          )}
        </div>
      )}
    </div>
  );
}

/** Reauth modal — same zero-credential notice, password wiped after submit. */
function ReauthModal({
  source,
  onClose,
  onSuccess,
  onError,
}: {
  source: SourceResponse;
  onClose: () => void;
  onSuccess: () => void | Promise<void>;
  onError: (message: string) => void;
}) {
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState('');
  const [submitting, setSubmitting] = useState(false);

  // Wipe the password when the modal closes / unmounts as well.
  useEffect(() => {
    return () => setPassword('');
  }, []);

  const onSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    setSubmitting(true);
    try {
      await api.post<SourceResponse>(`/api/sources/${source.sourceId}/reauth`, {
        kidsnoteUsername: username.trim(),
        kidsnotePassword: password,
      });
      await onSuccess();
    } catch (err) {
      const message = koreanMessageForError(err);
      setError(message);
      onError(message);
    } finally {
      // Always wipe the password from state immediately — success or failure.
      setPassword('');
      setSubmitting(false);
    }
  };

  return (
    <Modal title={`재인증 — ${source.label}`} onClose={onClose}>
      <p
        role="note"
        className="mb-3 rounded-lg border border-brand-200 bg-brand-50 px-3 py-2 text-xs font-medium text-brand-800"
      >
        {ZERO_CREDENTIAL_NOTICE}
      </p>
      <form onSubmit={onSubmit} className="flex flex-col gap-3" aria-label="재인증 폼">
        {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
        <Field label="키즈노트 아이디" htmlFor="reauth-username">
          <input
            id="reauth-username"
            className={inputClass}
            type="text"
            autoComplete="off"
            value={username}
            onChange={(e) => setUsername(e.target.value)}
            required
          />
        </Field>
        <Field label="키즈노트 비밀번호" htmlFor="reauth-password">
          <input
            id="reauth-password"
            className={inputClass}
            type="password"
            autoComplete="off"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            required
          />
        </Field>
        <div className="flex gap-2">
          <button
            type="button"
            className={buttonSecondary + ' flex-1'}
            onClick={() => {
              setPassword('');
              onClose();
            }}
          >
            취소
          </button>
          <button type="submit" className={buttonPrimary + ' flex-1'} disabled={submitting}>
            {submitting ? '재인증 중…' : '재인증'}
          </button>
        </div>
      </form>
    </Modal>
  );
}
