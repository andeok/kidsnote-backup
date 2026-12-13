import { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';

import { api } from '../api/client';
import { koreanMessageForError } from '../api/errors';
import type { DashboardResponse, TargetResponse } from '../api/types';
import { AlertWebhookCard } from '../components/AlertWebhookCard';
import { PasswordChangeCard } from '../components/PasswordChangeCard';
import { formatKst } from '../components/format';
import { ErrorBanner, Skeleton, Spinner, StatusBadge } from '../components/ui';

const CHANNEL_LABELS: Record<string, string> = {
  NAVER_MYBOX: '네이버 MYBOX',
  SFTP_OUTBOX: 'SFTP / 픽셀 Outbox',
  ONEDRIVE: 'OneDrive',
  GOOGLE_DRIVE: '구글 드라이브',
  TELEGRAM: '텔레그램 봇',
};

export function channelLabel(type: string): string {
  return CHANNEL_LABELS[type] ?? type;
}

export function DashboardPage() {
  const [dashboard, setDashboard] = useState<DashboardResponse | null>(null);
  const [targets, setTargets] = useState<TargetResponse[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    Promise.all([api.get<DashboardResponse>('/api/dashboard'), api.get<TargetResponse[]>('/api/targets')])
      .then(([dash, targetList]) => {
        if (cancelled) return;
        setDashboard(dash);
        setTargets(targetList);
      })
      .catch((err) => {
        if (!cancelled) setError(koreanMessageForError(err));
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, []);

  if (loading) {
    return (
      <div aria-label="대시보드 로딩 중">
        <Spinner />
        <Skeleton className="mb-3 h-24 w-full" />
        <Skeleton className="mb-3 h-24 w-full" />
        <Skeleton className="h-32 w-full" />
      </div>
    );
  }

  if (!dashboard) {
    return <ErrorBanner message={error || '대시보드를 불러오지 못했습니다.'} />;
  }

  const unhealthyTargetsCount = dashboard.authFailedTargetsCount + dashboard.quotaFullTargetsCount;
  const noSetup = dashboard.sourcesCount === 0 && dashboard.targetsCount === 0;

  return (
    <div className="flex flex-col gap-4">
      <h1 className="text-xl font-bold text-slate-900">대시보드</h1>
      {error && <ErrorBanner message={error} onDismiss={() => setError('')} />}

      {dashboard.expiredSourcesCount > 0 && (
        <section
          aria-label="만료된 키즈노트 연동 경고"
          className="rounded-xl border border-red-300 bg-red-50 p-4"
        >
          <p className="font-semibold text-red-800">
            키즈노트 세션이 만료된 연동이 {dashboard.expiredSourcesCount}개 있습니다.
          </p>
          <p className="mt-1 text-sm text-red-700">세션 재인증 후 수집이 다시 시작됩니다.</p>
          <Link
            to="/sources"
            className="mt-3 inline-block min-h-11 rounded-lg bg-red-600 px-4 py-2 text-sm font-semibold text-white hover:bg-red-700"
          >
            세션 재인증하기
          </Link>
        </section>
      )}

      {unhealthyTargetsCount > 0 && (
        <section
          aria-label="점검이 필요한 백업 채널 경고"
          className="rounded-xl border border-amber-300 bg-amber-50 p-4"
        >
          <p className="font-semibold text-amber-800">
            점검이 필요한 백업 채널이 {unhealthyTargetsCount}개 있습니다. (인증 실패{' '}
            {dashboard.authFailedTargetsCount}개, 용량 부족 {dashboard.quotaFullTargetsCount}개)
          </p>
          <p className="mt-1 text-sm text-amber-700">채널 설정을 확인하고 다시 연결해 주세요.</p>
          <Link
            to="/targets"
            className="mt-3 inline-block min-h-11 rounded-lg bg-amber-600 px-4 py-2 text-sm font-semibold text-white hover:bg-amber-700"
          >
            채널 설정 확인
          </Link>
        </section>
      )}

      {noSetup && (
        <section aria-label="시작 안내" className="rounded-xl border border-brand-200 bg-brand-50 p-4">
          <p className="font-semibold text-brand-800">아직 연동된 항목이 없습니다. 이렇게 시작해 보세요.</p>
          <ol className="mt-2 list-decimal space-y-1 pl-5 text-sm text-brand-900">
            <li>
              <Link to="/sources" className="font-semibold underline">
                키즈노트 연동
              </Link>{' '}
              — 아이의 사진을 수집할 계정을 연결합니다.
            </li>
            <li>
              <Link to="/targets" className="font-semibold underline">
                백업 채널 등록
              </Link>{' '}
              — 네이버 MYBOX 또는 SFTP Outbox를 등록합니다.
            </li>
            <li>구독 연결 — 어떤 아이의 사진을 어느 채널로 보낼지 연결합니다.</li>
          </ol>
        </section>
      )}

      <section aria-label="요약 지표" className="grid grid-cols-2 gap-3">
        <div className="rounded-xl border border-slate-200 bg-white p-4">
          <p className="text-xs text-slate-500">최근 수집 사진</p>
          <p className="mt-1 text-2xl font-bold text-slate-900">{dashboard.recentPhotosCount}장</p>
        </div>
        <div className="rounded-xl border border-slate-200 bg-white p-4">
          <p className="text-xs text-slate-500">연동된 수집원 / 채널</p>
          <p className="mt-1 text-2xl font-bold text-slate-900">
            {dashboard.sourcesCount}개 / {dashboard.targetsCount}개
          </p>
        </div>
        <div className="rounded-xl border border-slate-200 bg-white p-4">
          <p className="text-xs text-slate-500">전송 완료 / 대기 / 실패</p>
          <p className="mt-1 text-2xl font-bold text-slate-900">
            {dashboard.successJobs} / {dashboard.pendingJobs} / {dashboard.failedJobs}
          </p>
        </div>
        <div className="rounded-xl border border-slate-200 bg-white p-4">
          <p className="text-xs text-slate-500">마지막 확인 시각</p>
          <p className="mt-1 text-sm font-semibold text-slate-900">{formatKst(dashboard.lastCheckedAt)}</p>
        </div>
      </section>

      <section aria-label="채널별 전송 현황" className="flex flex-col gap-3">
        <div className="flex items-center justify-between">
          <h2 className="text-base font-bold text-slate-900">채널별 전송 현황</h2>
          <p className="text-xs text-slate-500">
            성공 {dashboard.successJobs} / 대기 {dashboard.pendingJobs} / 실패 {dashboard.failedJobs} / 만료{' '}
            {dashboard.expiredJobs}
          </p>
        </div>
        {targets.length === 0 ? (
          <p className="rounded-xl border border-dashed border-slate-300 bg-white p-4 text-sm text-slate-500">
            등록된 백업 채널이 없습니다.
          </p>
        ) : (
          targets.map((target) => (
            <div
              key={target.targetId}
              className="flex items-center justify-between gap-3 rounded-xl border border-slate-200 bg-white p-4"
            >
              <div className="min-w-0">
                <p className="truncate font-semibold text-slate-900">{target.label}</p>
                <p className="mt-0.5 text-xs text-slate-500">{channelLabel(target.channelType)}</p>
              </div>
              <StatusBadge status={target.status} />
            </div>
          ))
        )}
      </section>

      <AlertWebhookCard />

      <PasswordChangeCard />
    </div>
  );
}
