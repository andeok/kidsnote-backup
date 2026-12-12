import { useCallback, useEffect, useMemo, useState, type FormEvent } from 'react';

import { api } from '../api/client';
import { koreanMessageForError } from '../api/errors';
import type {
  ChannelType,
  SourceResponse,
  SubscriptionResponse,
  TargetResponse,
  TargetStatus,
} from '../api/types';
import { channelLabel } from './DashboardPage';
import { formatKst } from '../components/format';
import {
  buttonPrimary,
  buttonSecondary,
  ConfirmButton,
  ErrorBanner,
  Field,
  InfoBanner,
  inputClass,
  Skeleton,
  Spinner,
  StatusBadge,
  ToggleSwitch,
} from '../components/ui';

const SUPPORTED_CHANNELS: { type: ChannelType; description: string }[] = [
  { type: 'NAVER_MYBOX', description: '네이버 MYBOX에 월별 폴더로 업로드' },
  { type: 'SFTP_OUTBOX', description: '픽셀 1 Outbox 폴더로 파일 복사' },
  { type: 'ONEDRIVE', description: 'OneDrive에 월별 폴더로 업로드' },
];

const PLANNED_CHANNELS: { type: ChannelType; description: string }[] = [
  { type: 'GOOGLE_DRIVE', description: '구글 드라이브' },
  { type: 'TELEGRAM', description: '텔레그램 봇' },
];

const UNHEALTHY_STATUSES: TargetStatus[] = ['AUTH_FAILED', 'QUOTA_FULL'];

interface TargetFormState {
  label: string;
  channelType: ChannelType;
  sftpSubDir: string;
  naverPat: string;
  naverRootFolderId: string;
  oneDriveClientId: string;
  oneDriveClientSecret: string;
  oneDriveRefreshToken: string;
  oneDriveFolderPath: string;
}

const EMPTY_FORM: TargetFormState = {
  label: '',
  channelType: 'NAVER_MYBOX',
  sftpSubDir: '',
  naverPat: '',
  naverRootFolderId: '',
  oneDriveClientId: '',
  oneDriveClientSecret: '',
  oneDriveRefreshToken: '',
  oneDriveFolderPath: 'Kidsnote',
};

export function TargetsPage() {
  const [targets, setTargets] = useState<TargetResponse[]>([]);
  const [sources, setSources] = useState<SourceResponse[]>([]);
  const [subscriptions, setSubscriptions] = useState<SubscriptionResponse[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  const [editingId, setEditingId] = useState<number | null>(null);
  const [form, setForm] = useState<TargetFormState>(EMPTY_FORM);
  const [submitting, setSubmitting] = useState(false);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [togglingKey, setTogglingKey] = useState<string | null>(null);

  const load = useCallback(async () => {
    const [targetList, sourceList, subList] = await Promise.all([
      api.get<TargetResponse[]>('/api/targets'),
      api.get<SourceResponse[]>('/api/sources'),
      api.get<SubscriptionResponse[]>('/api/subscriptions'),
    ]);
    setTargets(targetList);
    setSources(sourceList);
    setSubscriptions(subList);
  }, []);

  useEffect(() => {
    setLoading(true);
    load()
      .catch((err) => setError(koreanMessageForError(err)))
      .finally(() => setLoading(false));
  }, [load]);

  const enabledMap = useMemo(() => {
    const map = new Map<string, boolean>();
    for (const sub of subscriptions) map.set(`${sub.sourceId}:${sub.targetId}`, sub.enabled);
    return map;
  }, [subscriptions]);

  const resetForm = () => {
    setEditingId(null);
    setForm({ ...EMPTY_FORM, naverPat: '', oneDriveRefreshToken: '', oneDriveClientSecret: '' });
  };

  const onEdit = (target: TargetResponse) => {
    setEditingId(target.targetId);
    setForm({
      label: target.label,
      channelType: target.channelType,
      sftpSubDir: target.outboxSubDir ?? '',
      // SECURITY: the stored PAT is never exposed (hasPat only); a fresh PAT
      // must be entered on edit — the field starts empty and stays empty.
      naverPat: '',
      naverRootFolderId: '',
      // SECURITY: same for OneDrive — only the non-sensitive folderPath summary
      // is exposed; clientId is re-entered and the secrets start empty.
      oneDriveClientId: '',
      oneDriveClientSecret: '',
      oneDriveRefreshToken: '',
      oneDriveFolderPath: target.folderPath ?? 'Kidsnote',
    });
    setError('');
    setNotice('');
    window.scrollTo({ top: 0 });
  };

  const onSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    setNotice('');
    setSubmitting(true);
    const body = {
      label: form.label.trim(),
      channelType: form.channelType,
      sftpSubDir: form.channelType === 'SFTP_OUTBOX' ? form.sftpSubDir.trim() : null,
      naverPat: form.channelType === 'NAVER_MYBOX' ? form.naverPat : null,
      naverRootFolderId: form.channelType === 'NAVER_MYBOX' ? form.naverRootFolderId.trim() : null,
      oneDriveClientId: form.channelType === 'ONEDRIVE' ? form.oneDriveClientId.trim() : null,
      oneDriveClientSecret: form.channelType === 'ONEDRIVE' ? form.oneDriveClientSecret : null,
      oneDriveRefreshToken: form.channelType === 'ONEDRIVE' ? form.oneDriveRefreshToken : null,
      oneDriveFolderPath: form.channelType === 'ONEDRIVE' ? form.oneDriveFolderPath.trim() : null,
    };
    try {
      if (editingId === null) {
        await api.post<TargetResponse>('/api/targets', body);
        setNotice('백업 채널이 추가되었습니다.');
      } else {
        await api.put<TargetResponse>(`/api/targets/${editingId}`, body);
        setNotice(
          '채널 설정이 저장되었습니다. 저장에 성공하면 채널이 자동으로 ACTIVE 상태로 전환됩니다.',
        );
      }
      resetForm();
      await load();
    } catch (err) {
      setError(koreanMessageForError(err));
    } finally {
      // Always wipe the secrets from state right after submit (success or failure):
      // Naver PAT + OneDrive Refresh Token / Client Secret.
      setForm((prev) => ({ ...prev, naverPat: '', oneDriveRefreshToken: '', oneDriveClientSecret: '' }));
      setSubmitting(false);
    }
  };

  const onDelete = async (target: TargetResponse) => {
    setBusyId(target.targetId);
    setError('');
    try {
      await api.delete<void>(`/api/targets/${target.targetId}`);
      if (editingId === target.targetId) resetForm();
      await load();
    } catch (err) {
      setError(koreanMessageForError(err));
    } finally {
      setBusyId(null);
    }
  };

  const onToggleSubscription = async (sourceId: number, targetId: number, next: boolean) => {
    const key = `${sourceId}:${targetId}`;
    const prev = enabledMap.get(key) ?? false;
    // Optimistic update; roll back on failure.
    setSubscriptions((list) => {
      const others = list.filter((s) => !(s.sourceId === sourceId && s.targetId === targetId));
      return [...others, { sourceId, targetId, enabled: next }];
    });
    setTogglingKey(key);
    setError('');
    try {
      await api.put<SubscriptionResponse>('/api/subscriptions', { sourceId, targetId, enabled: next });
    } catch (err) {
      setSubscriptions((list) => {
        const others = list.filter((s) => !(s.sourceId === sourceId && s.targetId === targetId));
        return [...others, { sourceId, targetId, enabled: prev }];
      });
      setError(koreanMessageForError(err));
    } finally {
      setTogglingKey(null);
    }
  };

  if (loading) {
    return (
      <div aria-label="백업 채널 로딩 중">
        <Spinner />
        <Skeleton className="mb-3 h-28 w-full" />
        <Skeleton className="h-28 w-full" />
      </div>
    );
  }

  return (
    <div className="flex flex-col gap-4">
      <h1 className="text-xl font-bold text-slate-900">백업 채널 & 구독 연결</h1>

      {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}
      {notice && <InfoBanner message={notice} />}

      <form
        onSubmit={onSubmit}
        aria-label={editingId === null ? '새 백업 채널 추가 폼' : '백업 채널 수정 폼'}
        className="flex flex-col gap-3 rounded-xl border border-slate-200 bg-white p-4"
      >
        <h2 className="text-base font-bold text-slate-900">
          {editingId === null ? '새 채널 추가' : `채널 수정 #${editingId}`}
        </h2>

        <fieldset className="flex flex-col gap-2">
          <legend className="text-sm font-semibold text-slate-800">채널 선택</legend>
          <div className="grid grid-cols-2 gap-2">
            {SUPPORTED_CHANNELS.map((ch) => (
              <label
                key={ch.type}
                className={`flex min-h-11 cursor-pointer flex-col rounded-lg border p-3 text-sm ${
                  form.channelType === ch.type
                    ? 'border-brand-500 bg-brand-50 ring-2 ring-brand-200'
                    : 'border-slate-300 bg-white'
                } ${editingId !== null ? 'cursor-not-allowed opacity-70' : ''}`}
              >
                <span className="flex items-center gap-2">
                  <input
                    type="radio"
                    name="channelType"
                    value={ch.type}
                    checked={form.channelType === ch.type}
                    disabled={editingId !== null}
                    onChange={() => setForm((prev) => ({ ...prev, channelType: ch.type }))}
                  />
                  <span className="font-semibold">{channelLabel(ch.type)}</span>
                </span>
                <span className="mt-1 text-xs text-slate-500">{ch.description}</span>
              </label>
            ))}
            {PLANNED_CHANNELS.map((ch) => (
              <div
                key={ch.type}
                aria-disabled="true"
                className="flex min-h-11 flex-col rounded-lg border border-dashed border-slate-300 bg-slate-50 p-3 text-sm opacity-60"
              >
                <span className="flex items-center justify-between">
                  <span className="font-semibold text-slate-500">{channelLabel(ch.type)}</span>
                  <span className="rounded-full bg-slate-200 px-2 py-0.5 text-xs font-semibold text-slate-600">
                    준비 중
                  </span>
                </span>
                <span className="mt-1 text-xs text-slate-400">{ch.description} (Phase 2 예정)</span>
              </div>
            ))}
          </div>
        </fieldset>

        <Field label="채널 이름" htmlFor="target-label">
          <input
            id="target-label"
            className={inputClass}
            type="text"
            placeholder="예: 아내 MYBOX"
            value={form.label}
            onChange={(e) => setForm((prev) => ({ ...prev, label: e.target.value }))}
            required
          />
        </Field>

        {form.channelType === 'SFTP_OUTBOX' && (
          <Field
            label="Outbox 하위 경로"
            htmlFor="target-sftp-subdir"
            hint="예: pixel1 — Outbox 폴더 아래의 하위 경로입니다"
          >
            <input
              id="target-sftp-subdir"
              className={inputClass}
              type="text"
              autoComplete="off"
              placeholder="예: pixel1"
              value={form.sftpSubDir}
              onChange={(e) => setForm((prev) => ({ ...prev, sftpSubDir: e.target.value }))}
              required
            />
          </Field>
        )}

        {form.channelType === 'NAVER_MYBOX' && (
          <>
            <Field
              label="네이버 MYBOX PAT"
              htmlFor="target-naver-pat"
              hint={
                editingId !== null
                  ? '기존 PAT는 표시되지 않습니다. 새 PAT를 입력해 주세요.'
                  : 'PAT는 서버에 암호화되어 저장되며, 이 입력값은 제출 즉시 지워집니다.'
              }
            >
              <input
                id="target-naver-pat"
                className={inputClass}
                type="password"
                autoComplete="off"
                placeholder="새 PAT 입력"
                value={form.naverPat}
                onChange={(e) => setForm((prev) => ({ ...prev, naverPat: e.target.value }))}
                required
              />
            </Field>
            <Field label="루트 폴더 ID" htmlFor="target-root-folder">
              <input
                id="target-root-folder"
                className={inputClass}
                type="text"
                autoComplete="off"
                placeholder="네이버 MYBOX 루트 폴더 ID"
                value={form.naverRootFolderId}
                onChange={(e) => setForm((prev) => ({ ...prev, naverRootFolderId: e.target.value }))}
                required
              />
            </Field>
          </>
        )}

        {form.channelType === 'ONEDRIVE' && (
          <>
            <Field
              label="폴더 경로"
              htmlFor="target-onedrive-folder"
              hint="OneDrive 루트 아래의 백업 폴더입니다. 사진은 yyyy-MM 월별 하위 폴더로 업로드됩니다 (기본값: Kidsnote)"
            >
              <input
                id="target-onedrive-folder"
                className={inputClass}
                type="text"
                autoComplete="off"
                placeholder="Kidsnote"
                value={form.oneDriveFolderPath}
                onChange={(e) => setForm((prev) => ({ ...prev, oneDriveFolderPath: e.target.value }))}
                required
              />
            </Field>
            <Field
              label="Client ID"
              htmlFor="target-onedrive-client-id"
              hint="Microsoft Entra 앱 등록의 Application (client) ID입니다"
            >
              <input
                id="target-onedrive-client-id"
                className={inputClass}
                type="text"
                autoComplete="off"
                placeholder="예: 12345678-1234-1234-1234-1234567890ab"
                value={form.oneDriveClientId}
                onChange={(e) => setForm((prev) => ({ ...prev, oneDriveClientId: e.target.value }))}
                required
              />
            </Field>
            <Field
              label="Refresh Token"
              htmlFor="target-onedrive-refresh-token"
              hint={
                editingId !== null
                  ? '기존 Refresh Token은 표시되지 않습니다. 새 Refresh Token을 입력해 주세요.'
                  : '서버에 암호화되어 저장되며, 이 입력값은 제출 즉시 지워집니다.'
              }
            >
              <input
                id="target-onedrive-refresh-token"
                className={inputClass}
                type="password"
                autoComplete="off"
                placeholder="새 Refresh Token 입력"
                value={form.oneDriveRefreshToken}
                onChange={(e) => setForm((prev) => ({ ...prev, oneDriveRefreshToken: e.target.value }))}
                required
              />
            </Field>
            <Field
              label="Client Secret (선택)"
              htmlFor="target-onedrive-client-secret"
              hint="기밀 클라이언트인 경우에만 입력합니다. 제출 즉시 지워집니다."
            >
              <input
                id="target-onedrive-client-secret"
                className={inputClass}
                type="password"
                autoComplete="off"
                placeholder="선택 입력"
                value={form.oneDriveClientSecret}
                onChange={(e) => setForm((prev) => ({ ...prev, oneDriveClientSecret: e.target.value }))}
              />
            </Field>
          </>
        )}

        <div className="flex gap-2">
          {editingId !== null && (
            <button type="button" className={buttonSecondary} onClick={resetForm}>
              취소
            </button>
          )}
          <button type="submit" className={buttonPrimary + ' flex-1'} disabled={submitting}>
            {submitting ? '저장 중…' : editingId === null ? '채널 추가' : '채널 저장'}
          </button>
        </div>
      </form>

      <section aria-label="내 백업 채널 목록" className="flex flex-col gap-3">
        <h2 className="text-base font-bold text-slate-900">내 채널 목록</h2>
        {targets.length === 0 ? (
          <p className="rounded-xl border border-dashed border-slate-300 bg-white p-4 text-sm text-slate-500">
            등록된 백업 채널이 없습니다. 위 폼에서 채널을 추가하세요.
          </p>
        ) : (
          targets.map((target) => (
            <div
              key={target.targetId}
              className="flex flex-col gap-2 rounded-xl border border-slate-200 bg-white p-4"
            >
              <div className="flex items-center justify-between gap-2">
                <p className="truncate font-semibold text-slate-900">{target.label}</p>
                <StatusBadge status={target.status} />
              </div>
              <p className="text-xs text-slate-500">
                {channelLabel(target.channelType)}
                {target.outboxSubDir ? ` · Outbox 경로: ${target.outboxSubDir}` : ''}
                {target.channelType === 'NAVER_MYBOX' ? ` · PAT ${target.hasPat ? '등록됨' : '미등록'}` : ''}
                {target.channelType === 'ONEDRIVE'
                  ? ` · 폴더 경로: ${target.folderPath ?? 'Kidsnote'} · 자격 증명 ${target.hasCredentials ? '등록됨' : '미등록'}`
                  : ''}
              </p>
              {UNHEALTHY_STATUSES.includes(target.status) && (
                <p role="alert" className="rounded-lg bg-amber-50 px-3 py-2 text-xs font-semibold text-amber-800">
                  이 채널은 재설정이 필요합니다. 위 폼에서 수정·저장하면 ACTIVE로 자동 전환됩니다.
                </p>
              )}
              <p className="text-xs text-slate-400">등록일: {formatKst(target.createdAt)}</p>
              <div className="flex flex-wrap gap-2">
                <button
                  type="button"
                  className={buttonSecondary}
                  disabled={busyId === target.targetId}
                  onClick={() => onEdit(target)}
                >
                  수정
                </button>
                <ConfirmButton
                  label="삭제"
                  disabled={busyId === target.targetId}
                  onConfirm={() => void onDelete(target)}
                />
              </div>
            </div>
          ))
        )}
      </section>

      <section aria-label="구독 연결" className="flex flex-col gap-3">
        <h2 className="text-base font-bold text-slate-900">구독 연결</h2>
        {sources.length === 0 || targets.length === 0 ? (
          <p className="rounded-xl border border-dashed border-slate-300 bg-white p-4 text-sm text-slate-500">
            {sources.length === 0 && targets.length === 0
              ? '키즈노트 연동과 백업 채널을 먼저 등록하면 구독을 연결할 수 있습니다.'
              : sources.length === 0
                ? '키즈노트 연동을 먼저 등록해 주세요.'
                : '백업 채널을 먼저 등록해 주세요.'}
          </p>
        ) : (
          <div className="flex flex-col gap-2">
            {sources.map((source) =>
              targets.map((target) => {
                const key = `${source.sourceId}:${target.targetId}`;
                const enabled = enabledMap.get(key) ?? false;
                return (
                  <div
                    key={key}
                    className="flex items-center justify-between gap-3 rounded-xl border border-slate-200 bg-white p-3"
                  >
                    <p className="min-w-0 text-sm text-slate-800">
                      <span className="font-semibold">{source.label}</span>
                      <span className="mx-1 text-slate-400">→</span>
                      <span>{target.label}</span>
                      <span className="ml-1 text-xs text-slate-400">({channelLabel(target.channelType)})</span>
                    </p>
                    <ToggleSwitch
                      checked={enabled}
                      disabled={togglingKey === key}
                      label={`${source.label} → ${target.label} 구독 ${enabled ? '해제' : '설정'}`}
                      onChange={(next) => void onToggleSubscription(source.sourceId, target.targetId, next)}
                    />
                  </div>
                );
              }),
            )}
          </div>
        )}
      </section>
    </div>
  );
}
