import { describe, expect, it } from 'vitest';
import { fireEvent, screen, waitFor } from '@testing-library/react';

import { TargetsPage } from './TargetsPage';
import type { SourceResponse, SubscriptionResponse, TargetResponse } from '../api/types';
import {
  errorReply,
  jsonReply,
  renderWithProviders,
  setXsrfCookie,
  stubFetch,
} from '../test/testUtils';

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

const SFTP_TARGET: TargetResponse = {
  targetId: 2,
  label: '남편 픽셀1',
  channelType: 'SFTP_OUTBOX',
  status: 'ACTIVE',
  createdAt: '2026-12-01T00:00:00Z',
  outboxSubDir: 'pixel1',
  hasPat: false,
  folderPath: null,
  hasCredentials: false,
};

const ONEDRIVE_TARGET: TargetResponse = {
  targetId: 3,
  label: '우리 OneDrive',
  channelType: 'ONEDRIVE',
  status: 'ACTIVE',
  createdAt: '2026-12-01T00:00:00Z',
  outboxSubDir: null,
  hasPat: false,
  folderPath: 'Kidsnote',
  hasCredentials: true,
};

const SOURCE: SourceResponse = {
  sourceId: 1,
  label: '우리 아이',
  status: 'ACTIVE',
  lastCheckedAt: null,
  createdAt: null,
};

const SUBSCRIPTION: SubscriptionResponse = { sourceId: 1, targetId: 2, enabled: true };

function stubAll(overrides?: {
  targets?: TargetResponse[];
  subscriptions?: SubscriptionResponse[];
  onPutSubscription?: (body: unknown) => { status: number; body?: unknown };
  onPostTarget?: (body: unknown) => { status: number; body?: unknown };
  onPutTarget?: (body: unknown) => { status: number; body?: unknown };
}) {
  return stubFetch((url, init) => {
    const method = init.method ?? 'GET';
    if (url === '/api/targets' && method === 'GET') return jsonReply(overrides?.targets ?? [MYBOX_TARGET, SFTP_TARGET]);
    if (url === '/api/targets' && method === 'POST') {
      const r = overrides?.onPostTarget?.(JSON.parse((init.body as string) ?? '{}')) ?? { status: 201, body: MYBOX_TARGET };
      return r;
    }
    if (url.startsWith('/api/targets/') && method === 'PUT') {
      const r = overrides?.onPutTarget?.(JSON.parse((init.body as string) ?? '{}')) ?? { status: 200, body: MYBOX_TARGET };
      return r;
    }
    if (url === '/api/sources') return jsonReply([SOURCE]);
    if (url === '/api/subscriptions' && method === 'PUT') {
      const r = overrides?.onPutSubscription?.(JSON.parse((init.body as string) ?? '{}')) ?? { status: 200, body: SUBSCRIPTION };
      return r;
    }
    if (url === '/api/subscriptions' && method === 'GET') return jsonReply(overrides?.subscriptions ?? [SUBSCRIPTION]);
    return errorReply('NOT_FOUND', 404);
  });
}

describe('TargetsPage', () => {
  it('renders channel cards, error-state badge, planned channels and subscription switches', async () => {
    stubAll();
    renderWithProviders(<TargetsPage />);
    expect((await screen.findAllByText('아내 MYBOX')).length).toBeGreaterThanOrEqual(1);
    expect(screen.getAllByText('남편 픽셀1').length).toBeGreaterThanOrEqual(1);
    // AUTH_FAILED -> reconfigure notice
    expect(screen.getByText(/재설정이 필요합니다/)).toBeInTheDocument();
    // status badges
    expect(screen.getByText('인증 실패')).toBeInTheDocument();
    // planned Phase-2 channels are disabled "준비 중"
    expect(screen.getAllByText('준비 중')).toHaveLength(2);
    // subscription switches: source x 2 targets
    const on = screen.getByRole('switch', { name: '우리 아이 → 남편 픽셀1 구독 해제' });
    expect(on).toHaveAttribute('aria-checked', 'true');
    const off = screen.getByRole('switch', { name: '우리 아이 → 아내 MYBOX 구독 설정' });
    expect(off).toHaveAttribute('aria-checked', 'false');
  });

  it('toggles a subscription off via PUT (optimistic) and keeps it off on success', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAll({
      onPutSubscription: () => ({ status: 200, body: { sourceId: 1, targetId: 2, enabled: false } }),
    });
    renderWithProviders(<TargetsPage />);
    const toggle = await screen.findByRole('switch', { name: '우리 아이 → 남편 픽셀1 구독 해제' });
    fireEvent.click(toggle);
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/subscriptions' && (init as RequestInit).method === 'PUT',
      );
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({
        sourceId: 1,
        targetId: 2,
        enabled: false,
      });
      expect(((call![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    });
    expect(await screen.findByRole('switch', { name: '우리 아이 → 남편 픽셀1 구독 설정' })).toHaveAttribute(
      'aria-checked',
      'false',
    );
  });

  it('rolls back the optimistic toggle and shows an error when the PUT fails', async () => {
    setXsrfCookie('tok');
    stubAll({ onPutSubscription: () => errorReply('INTERNAL_ERROR', 500) });
    renderWithProviders(<TargetsPage />);
    const toggle = await screen.findByRole('switch', { name: '우리 아이 → 남편 픽셀1 구독 해제' });
    fireEvent.click(toggle);
    expect(await screen.findByText(/일시적인 오류가 발생했습니다/)).toBeInTheDocument();
    // rolled back to enabled
    expect(
      await screen.findByRole('switch', { name: '우리 아이 → 남편 픽셀1 구독 해제' }),
    ).toHaveAttribute('aria-checked', 'true');
  });

  it('submits the SFTP_OUTBOX form with sftpSubDir', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAll({
      onPostTarget: (body) => {
        const b = body as { channelType: string; sftpSubDir: string };
        return { status: 201, body: { ...SFTP_TARGET, targetId: 9, label: b.sftpSubDir ? 'new' : 'x' } };
      },
    });
    renderWithProviders(<TargetsPage />);
    await screen.findByText('내 채널 목록');
    fireEvent.click(screen.getByRole('radio', { name: /SFTP/ }));
    fireEvent.change(screen.getByLabelText('채널 이름'), { target: { value: '새 픽셀' } });
    fireEvent.change(screen.getByLabelText('Outbox 하위 경로'), { target: { value: 'pixel1' } });
    fireEvent.click(screen.getByRole('button', { name: '채널 추가' }));
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/targets' && (init as RequestInit).method === 'POST',
      );
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({
        label: '새 픽셀',
        channelType: 'SFTP_OUTBOX',
        sftpSubDir: 'pixel1',
        naverPat: null,
        naverRootFolderId: null,
        oneDriveClientId: null,
        oneDriveClientSecret: null,
        oneDriveRefreshToken: null,
        oneDriveFolderPath: null,
      });
    });
  });

  it('submits the NAVER_MYBOX form with the PAT, never exposes it, and wipes it after submit', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAll();
    renderWithProviders(<TargetsPage />);
    await screen.findByText('내 채널 목록');
    // NAVER_MYBOX is the default selection
    const patInput = screen.getByLabelText('네이버 MYBOX PAT') as HTMLInputElement;
    expect(patInput).toHaveAttribute('type', 'password');
    expect(patInput).toHaveAttribute('autocomplete', 'off');
    fireEvent.change(screen.getByLabelText('채널 이름'), { target: { value: '새 MYBOX' } });
    fireEvent.change(patInput, { target: { value: 'pat-secret-123' } });
    fireEvent.change(screen.getByLabelText('루트 폴더 ID'), { target: { value: 'root-1' } });
    fireEvent.click(screen.getByRole('button', { name: '채널 추가' }));
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/targets' && (init as RequestInit).method === 'POST',
      );
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({
        label: '새 MYBOX',
        channelType: 'NAVER_MYBOX',
        sftpSubDir: null,
        naverPat: 'pat-secret-123',
        naverRootFolderId: 'root-1',
        oneDriveClientId: null,
        oneDriveClientSecret: null,
        oneDriveRefreshToken: null,
        oneDriveFolderPath: null,
      });
    });
    // PAT wiped from state right after submit
    await waitFor(() => expect(patInput.value).toBe(''));
  });

  it('loads an existing target into the edit form and saves via PUT', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAll();
    renderWithProviders(<TargetsPage />);
    const editButtons = await screen.findAllByRole('button', { name: '수정' });
    fireEvent.click(editButtons[0]); // MYBOX target
    expect(await screen.findByText('채널 수정 #1')).toBeInTheDocument();
    // channel type locked while editing
    expect(screen.getByRole('radio', { name: /MYBOX/ })).toBeDisabled();
    fireEvent.change(screen.getByLabelText('채널 이름'), { target: { value: '아내 MYBOX (수정)' } });
    fireEvent.change(screen.getByLabelText('네이버 MYBOX PAT'), { target: { value: 'new-pat' } });
    fireEvent.change(screen.getByLabelText('루트 폴더 ID'), { target: { value: 'root-9' } });
    fireEvent.click(screen.getByRole('button', { name: '채널 저장' }));
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/targets/1' && (init as RequestInit).method === 'PUT',
      );
      expect(call).toBeDefined();
      const body = JSON.parse((call![1] as RequestInit).body as string);
      expect(body.channelType).toBe('NAVER_MYBOX');
      expect(body.naverPat).toBe('new-pat');
    });
  });

  it('renders the OneDrive channel card, list summary and keeps only 2 planned channels', async () => {
    stubAll({ targets: [MYBOX_TARGET, SFTP_TARGET, ONEDRIVE_TARGET] });
    renderWithProviders(<TargetsPage />);
    // OneDrive is a supported (selectable) channel card now
    expect(await screen.findByRole('radio', { name: /OneDrive/ })).toBeInTheDocument();
    // planned Phase-2 channels stay disabled "준비 중" (GOOGLE_DRIVE + TELEGRAM only)
    expect(screen.getAllByText('준비 중')).toHaveLength(2);
    // list summary: folder path + credentials registered, never the secret values
    expect(screen.getAllByText('우리 OneDrive').length).toBeGreaterThanOrEqual(1);
    expect(
      screen.getByText(/폴더 경로: Kidsnote · 자격 증명 등록됨/),
    ).toBeInTheDocument();
  });

  it('submits the ONEDRIVE form with clientId/refreshToken/clientSecret/folderPath and wipes the secrets on success', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAll({
      targets: [ONEDRIVE_TARGET],
      onPostTarget: (body) => {
        const b = body as { channelType: string };
        return { status: 201, body: { ...ONEDRIVE_TARGET, targetId: 9, label: b.channelType } };
      },
    });
    renderWithProviders(<TargetsPage />);
    await screen.findByText('내 채널 목록');
    fireEvent.click(screen.getByRole('radio', { name: /OneDrive/ }));

    const folderInput = screen.getByLabelText('폴더 경로') as HTMLInputElement;
    expect(folderInput.value).toBe('Kidsnote'); // default folder path
    const clientIdInput = screen.getByLabelText('Client ID') as HTMLInputElement;
    const refreshInput = screen.getByLabelText('Refresh Token') as HTMLInputElement;
    const secretInput = screen.getByLabelText('Client Secret (선택)') as HTMLInputElement;
    // secrets are password inputs with autocomplete off
    expect(refreshInput).toHaveAttribute('type', 'password');
    expect(refreshInput).toHaveAttribute('autocomplete', 'off');
    expect(secretInput).toHaveAttribute('type', 'password');
    expect(secretInput).toHaveAttribute('autocomplete', 'off');

    fireEvent.change(screen.getByLabelText('채널 이름'), { target: { value: '새 OneDrive' } });
    fireEvent.change(folderInput, { target: { value: 'My Backup' } });
    fireEvent.change(clientIdInput, { target: { value: 'od-client-id-1' } });
    fireEvent.change(refreshInput, { target: { value: 'od-refresh-secret-1' } });
    fireEvent.change(secretInput, { target: { value: 'od-client-secret-1' } });
    fireEvent.click(screen.getByRole('button', { name: '채널 추가' }));

    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/targets' && (init as RequestInit).method === 'POST',
      );
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({
        label: '새 OneDrive',
        channelType: 'ONEDRIVE',
        sftpSubDir: null,
        naverPat: null,
        naverRootFolderId: null,
        oneDriveClientId: 'od-client-id-1',
        oneDriveClientSecret: 'od-client-secret-1',
        oneDriveRefreshToken: 'od-refresh-secret-1',
        oneDriveFolderPath: 'My Backup',
      });
    });
    // secrets wiped immediately after submit: on success the form resets (the
    // ONEDRIVE fields unmount), so no element may still display a secret value
    await waitFor(() => {
      expect(screen.queryByDisplayValue('od-refresh-secret-1')).toBeNull();
      expect(screen.queryByDisplayValue('od-client-secret-1')).toBeNull();
    });
  });

  it('wipes refreshToken/clientSecret immediately even when the ONEDRIVE submit fails', async () => {
    setXsrfCookie('tok');
    stubAll({
      targets: [ONEDRIVE_TARGET],
      onPostTarget: () => errorReply('ONEDRIVE_REFRESH_TOKEN_REQUIRED', 400),
    });
    renderWithProviders(<TargetsPage />);
    await screen.findByText('내 채널 목록');
    fireEvent.click(screen.getByRole('radio', { name: /OneDrive/ }));

    const refreshInput = screen.getByLabelText('Refresh Token') as HTMLInputElement;
    const secretInput = screen.getByLabelText('Client Secret (선택)') as HTMLInputElement;
    fireEvent.change(screen.getByLabelText('채널 이름'), { target: { value: '실패 OneDrive' } });
    fireEvent.change(screen.getByLabelText('Client ID'), { target: { value: 'od-client-id-1' } });
    fireEvent.change(refreshInput, { target: { value: 'od-refresh-secret-9' } });
    fireEvent.change(secretInput, { target: { value: 'od-client-secret-9' } });
    fireEvent.click(screen.getByRole('button', { name: '채널 추가' }));

    // the 400 error banner appears...
    expect(await screen.findByText(/OneDrive Refresh Token을 입력해 주세요/)).toBeInTheDocument();
    // ...and the sensitive inputs are wiped in the finally block regardless of failure
    await waitFor(() => {
      expect(refreshInput.value).toBe('');
      expect(secretInput.value).toBe('');
    });
    // non-secret fields survive so the user can fix the form
    expect((screen.getByLabelText('Client ID') as HTMLInputElement).value).toBe('od-client-id-1');
    expect((screen.getByLabelText('채널 이름') as HTMLInputElement).value).toBe('실패 OneDrive');
  });
});
