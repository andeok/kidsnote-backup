import { describe, expect, it } from 'vitest';
import { screen } from '@testing-library/react';

import { DashboardPage } from './DashboardPage';
import { jsonReply, renderWithProviders, stubFetch } from '../test/testUtils';
import type { DashboardResponse, TargetResponse } from '../api/types';

const BASE_DASHBOARD: DashboardResponse = {
  expiredSourcesCount: 0,
  authFailedTargetsCount: 0,
  quotaFullTargetsCount: 0,
  sourcesCount: 2,
  targetsCount: 1,
  recentPhotosCount: 5,
  lastCheckedAt: '2026-12-12T06:00:00Z',
  pendingJobs: 2,
  successJobs: 3,
  failedJobs: 1,
  expiredJobs: 0,
};

const MYBOX_TARGET: TargetResponse = {
  targetId: 1,
  label: '아내 MYBOX',
  channelType: 'NAVER_MYBOX',
  status: 'AUTH_FAILED',
  createdAt: '2026-12-01T00:00:00Z',
  outboxSubDir: null,
  hasPat: true,
  folderPath: null,
  hasCredentials: false,
};

function stubDashboard(dash: DashboardResponse, targets: TargetResponse[]) {
  return stubFetch((url) => {
    if (url === '/api/dashboard') return jsonReply(dash);
    if (url === '/api/targets') return jsonReply(targets);
    if (url === '/api/me/alert-webhook') return jsonReply({ configured: false, provider: null });
    return { status: 404, body: { code: 'NOT_FOUND', message: 'nf' } };
  });
}

describe('DashboardPage', () => {
  it('shows the red expired-source banner with a one-click reauth link', async () => {
    stubDashboard({ ...BASE_DASHBOARD, expiredSourcesCount: 2 }, [MYBOX_TARGET]);
    renderWithProviders(<DashboardPage />);
    const banner = await screen.findByLabelText('만료된 키즈노트 연동 경고');
    expect(banner).toHaveTextContent('키즈노트 세션이 만료된 연동이 2개 있습니다');
    const link = screen.getByRole('link', { name: '세션 재인증하기' });
    expect(link).toHaveAttribute('href', '/sources');
  });

  it('shows the unhealthy-target banner (authFailed + quotaFull) with a channel link', async () => {
    stubDashboard({ ...BASE_DASHBOARD, authFailedTargetsCount: 1, quotaFullTargetsCount: 2 }, [MYBOX_TARGET]);
    renderWithProviders(<DashboardPage />);
    const banner = await screen.findByLabelText('점검이 필요한 백업 채널 경고');
    expect(banner).toHaveTextContent('점검이 필요한 백업 채널이 3개 있습니다');
    const link = screen.getByRole('link', { name: '채널 설정 확인' });
    expect(link).toHaveAttribute('href', '/targets');
  });

  it('renders summary counters and the channel status list', async () => {
    stubDashboard(BASE_DASHBOARD, [MYBOX_TARGET]);
    renderWithProviders(<DashboardPage />);
    expect(await screen.findByText('5장')).toBeInTheDocument();
    expect(screen.getByText('2개 / 1개')).toBeInTheDocument();
    expect(screen.getByText('3 / 2 / 1')).toBeInTheDocument();
    // channel card
    expect(screen.getByText('아내 MYBOX')).toBeInTheDocument();
    expect(screen.getByText('네이버 MYBOX')).toBeInTheDocument();
    expect(screen.getByText('인증 실패')).toBeInTheDocument();
    // no banners when healthy
    expect(screen.queryByLabelText('만료된 키즈노트 연동 경고')).not.toBeInTheDocument();
    expect(screen.queryByLabelText('점검이 필요한 백업 채널 경고')).not.toBeInTheDocument();
  });

  it('shows the onboarding guide when nothing is set up', async () => {
    stubDashboard(
      { ...BASE_DASHBOARD, sourcesCount: 0, targetsCount: 0 },
      [],
    );
    renderWithProviders(<DashboardPage />);
    const onboarding = await screen.findByLabelText('시작 안내');
    expect(onboarding).toHaveTextContent('아직 연동된 항목이 없습니다');
    expect(screen.getByRole('link', { name: '키즈노트 연동' })).toHaveAttribute('href', '/sources');
    expect(screen.getByRole('link', { name: '백업 채널 등록' })).toHaveAttribute('href', '/targets');
  });
});
