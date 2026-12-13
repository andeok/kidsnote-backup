import { describe, expect, it } from 'vitest';
import { fireEvent, screen, waitFor, within } from '@testing-library/react';

import { SourcesPage } from './SourcesPage';
import { ZERO_CREDENTIAL_NOTICE, type SourceResponse } from '../api/types';
import {
  errorReply,
  jsonReply,
  renderWithProviders,
  setXsrfCookie,
  stubFetch,
} from '../test/testUtils';

const EXPIRED_SOURCE: SourceResponse = {
  sourceId: 1,
  label: '우리 아이',
  status: 'EXPIRED',
  lastCheckedAt: '2026-12-11T07:00:00Z',
  createdAt: '2026-12-01T00:00:00Z',
};

const ACTIVE_SOURCE: SourceResponse = {
  sourceId: 2,
  label: '두번째 아이',
  status: 'ACTIVE',
  lastCheckedAt: null,
  createdAt: '2026-12-02T00:00:00Z',
};

describe('SourcesPage', () => {
  it('always shows the zero-credential notice and renders status badges', async () => {
    stubFetch((url) => {
      if (url === '/api/sources' && !url.includes('reauth')) return jsonReply([EXPIRED_SOURCE, ACTIVE_SOURCE]);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    await screen.findByText('세션 만료');
    expect(screen.getAllByText(ZERO_CREDENTIAL_NOTICE).length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText('세션 만료')).toBeInTheDocument();
    expect(screen.getByText('정상')).toBeInTheDocument();
    expect(screen.getByText('우리 아이')).toBeInTheDocument();
  });

  it('disables the status toggle for EXPIRED and offers the red reauth button', async () => {
    stubFetch((url) => {
      if (url === '/api/sources') return jsonReply([EXPIRED_SOURCE]);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    const toggle = await screen.findByRole('button', { name: '일시정지/재개 불가' });
    expect(toggle).toBeDisabled();
    expect(screen.getByRole('button', { name: '재인증 필요' })).toBeEnabled();
  });

  it('toggles ACTIVE -> PAUSED via PATCH /api/sources/{id}/status', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/sources' && init.method === 'GET') return jsonReply([ACTIVE_SOURCE]);
      if (url === '/api/sources/2/status' && init.method === 'PATCH') {
        return jsonReply({ ...ACTIVE_SOURCE, status: 'PAUSED' });
      }
      if (url === '/api/sources' && init.method === undefined) return jsonReply([{ ...ACTIVE_SOURCE, status: 'PAUSED' }]);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    const toggle = await screen.findByRole('button', { name: '일시정지' });
    fireEvent.click(toggle);
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/sources/2/status' && (init as RequestInit).method === 'PATCH',
      );
      expect(call).toBeDefined();
      expect((call![1] as RequestInit).body).toBe(JSON.stringify({ status: 'PAUSED' }));
      expect(((call![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    });
    expect(await screen.findByText('일시정지')).toBeInTheDocument();
  });

  it('submits a new source, wipes the password immediately, and shows a notice', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([]);
      if (url === '/api/sources' && init.method === 'POST') {
        return jsonReply({ sourceId: 3, label: '새 아이', status: 'ACTIVE', lastCheckedAt: null, createdAt: null }, 201);
      }
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    await screen.findByLabelText('새 키즈노트 연동 추가 폼');

    fireEvent.change(screen.getByLabelText('연동 이름'), { target: { value: '새 아이' } });
    fireEvent.change(screen.getByLabelText('키즈노트 아이디'), { target: { value: 'kids-id' } });
    const pwInput = screen.getByLabelText('키즈노트 비밀번호') as HTMLInputElement;
    expect(pwInput).toHaveAttribute('type', 'password');
    expect(pwInput).toHaveAttribute('autocomplete', 'off');
    fireEvent.change(pwInput, { target: { value: 'super-secret' } });
    fireEvent.click(screen.getByRole('button', { name: '연동 추가' }));

    await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url === '/api/sources')).toBe(true));
    const postCall = fetchMock.mock.calls.find(
      ([url, init]) => url === '/api/sources' && (init as RequestInit).method === 'POST',
    )!;
    expect(JSON.parse((postCall[1] as RequestInit).body as string)).toEqual({
      label: '새 아이',
      kidsnoteUsername: 'kids-id',
      kidsnotePassword: 'super-secret',
    });
    // password state wiped right after submit
    await waitFor(() => expect(pwInput.value).toBe(''));
    expect(await screen.findByText('키즈노트 연동이 추가되었습니다.')).toBeInTheDocument();
  });

  it('shows the mapped Korean error and still wipes the password on failure', async () => {
    setXsrfCookie('tok');
    stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([]);
      if (url === '/api/sources' && init.method === 'POST') return errorReply('KIDSNOTE_AUTH_FAILED', 401);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    await screen.findByLabelText('새 키즈노트 연동 추가 폼');
    fireEvent.change(screen.getByLabelText('연동 이름'), { target: { value: 'x' } });
    fireEvent.change(screen.getByLabelText('키즈노트 아이디'), { target: { value: 'kids-id' } });
    const pwInput = screen.getByLabelText('키즈노트 비밀번호') as HTMLInputElement;
    fireEvent.change(pwInput, { target: { value: 'bad-secret' } });
    fireEvent.click(screen.getByRole('button', { name: '연동 추가' }));

    expect(await screen.findByRole('alert')).toHaveTextContent(
      '키즈노트 계정 로그인에 실패했습니다. 아이디와 비밀번호를 확인해 주세요.',
    );
    await waitFor(() => expect(pwInput.value).toBe(''));
  });

  it('reauthenticates an EXPIRED source through the modal (notice + password wipe)', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([EXPIRED_SOURCE]);
      if (url === '/api/sources/1/reauth' && init.method === 'POST') {
        return jsonReply({ ...EXPIRED_SOURCE, status: 'ACTIVE' });
      }
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    fireEvent.click(await screen.findByRole('button', { name: '재인증 필요' }));

    const dialog = await screen.findByRole('dialog');
    expect(dialog).toHaveTextContent(ZERO_CREDENTIAL_NOTICE);
    const pw = within(dialog).getByLabelText('키즈노트 비밀번호') as HTMLInputElement;
    expect(pw).toHaveAttribute('type', 'password');
    expect(pw).toHaveAttribute('autocomplete', 'off');
    fireEvent.change(within(dialog).getByLabelText('키즈노트 아이디'), { target: { value: 'kids-id' } });
    fireEvent.change(pw, { target: { value: 'new-secret' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '재인증' }));

    await waitFor(() => {
      const call = fetchMock.mock.calls.find(([url]) => url === '/api/sources/1/reauth');
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({
        kidsnoteUsername: 'kids-id',
        kidsnotePassword: 'new-secret',
      });
    });
    // modal closed after success
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(await screen.findByText('세션이 재발급되었습니다.')).toBeInTheDocument();
    // reopening the reauth form starts with a wiped password field
    fireEvent.click(screen.getByRole('button', { name: '재인증 필요' }));
    const dialog2 = await screen.findByRole('dialog');
    expect((within(dialog2).getByLabelText('키즈노트 비밀번호') as HTMLInputElement).value).toBe('');
  });

  it('wipes the reauth password immediately even when the reauth request fails (502)', async () => {
    setXsrfCookie('tok');
    stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([EXPIRED_SOURCE]);
      if (url === '/api/sources/1/reauth' && init.method === 'POST') return errorReply('KIDSNOTE_UNAVAILABLE', 502);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    fireEvent.click(await screen.findByRole('button', { name: '재인증 필요' }));
    const dialog = await screen.findByRole('dialog');
    const pw = within(dialog).getByLabelText('키즈노트 비밀번호') as HTMLInputElement;
    fireEvent.change(within(dialog).getByLabelText('키즈노트 아이디'), { target: { value: 'kids-id' } });
    fireEvent.change(pw, { target: { value: 'secret-pw' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '재인증' }));

    // error surfaced with the mapped Korean message...
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(
      '키즈노트 서버에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.',
    );
    // ...and the password field is wiped immediately (finally), modal still open
    await waitFor(() => expect(pw.value).toBe(''));
    expect(screen.getByRole('dialog')).toBeInTheDocument();
  });

  it('deletes a source after the two-step confirmation', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([ACTIVE_SOURCE]);
      if (url === '/api/sources/2' && init.method === 'DELETE') return { status: 204 };
      return jsonReply([]);
    });
    renderWithProviders(<SourcesPage />);
    fireEvent.click(await screen.findByRole('button', { name: '삭제' }));
    // second step: the armed confirm button
    fireEvent.click(screen.getByRole('button', { name: /정말 삭제할까요/ }));
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/sources/2' && (init as RequestInit).method === 'DELETE',
      );
      expect(call).toBeDefined();
    });
  });

  it('runs a manual backup without a date (body-less POST) and shows the inline success notice', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([ACTIVE_SOURCE]);
      if (url === '/api/sources/2/backup' && init.method === 'POST') return jsonReply({ status: 'ACCEPTED' }, 202);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    fireEvent.click(await screen.findByRole('button', { name: '수동 백업' }));
    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));

    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/sources/2/backup' && (init as RequestInit).method === 'POST',
      );
      expect(call).toBeDefined();
      // no date selected -> no request body at all (incremental backup)
      expect((call![1] as RequestInit).body).toBeUndefined();
      expect(((call![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    });
    expect(
      await screen.findByText('백업이 시작되었습니다. 완료되면 대시보드와 알림 웹훅으로 확인하실 수 있습니다.'),
    ).toBeInTheDocument();
  });

  it('runs a manual backup with sinceDate 2026-04-01 (POST body { sinceDate }) and supports 초기화', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([ACTIVE_SOURCE]);
      if (url === '/api/sources/2/backup' && init.method === 'POST') return jsonReply({ status: 'ACCEPTED' }, 202);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    fireEvent.click(await screen.findByRole('button', { name: '수동 백업' }));

    const sinceInput = screen.getByLabelText('수집 시작일 (선택 · KST 기준)') as HTMLInputElement;
    fireEvent.change(sinceInput, { target: { value: '2026-04-01' } });
    // 초기화 button appears once a date is set and clears the input again
    fireEvent.click(screen.getByRole('button', { name: '초기화' }));
    expect(sinceInput.value).toBe('');
    fireEvent.change(sinceInput, { target: { value: '2026-04-01' } });

    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/sources/2/backup' && (init as RequestInit).method === 'POST',
      );
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({ sinceDate: '2026-04-01' });
    });
    expect(
      await screen.findByText('백업이 시작되었습니다. 완료되면 대시보드와 알림 웹훅으로 확인하실 수 있습니다.'),
    ).toBeInTheDocument();
  });

  it('shows the Korean BACKUP_COOLDOWN (429) error inline in the source card', async () => {
    setXsrfCookie('tok');
    stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([ACTIVE_SOURCE]);
      if (url === '/api/sources/2/backup' && init.method === 'POST') return errorReply('BACKUP_COOLDOWN', 429);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    fireEvent.click(await screen.findByRole('button', { name: '수동 백업' }));
    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));

    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('최근에 수동 백업을 실행했습니다. 잠시 후 다시 시도해 주세요.');
  });

  it('shows the Korean NO_ENABLED_TARGETS (400) error inline in the source card', async () => {
    setXsrfCookie('tok');
    stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([ACTIVE_SOURCE]);
      if (url === '/api/sources/2/backup' && init.method === 'POST') return errorReply('NO_ENABLED_TARGETS', 400);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    fireEvent.click(await screen.findByRole('button', { name: '수동 백업' }));
    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));

    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('연결된 백업 채널이 없습니다. 먼저 백업 채널과 구독을 연결해 주세요.');
  });

  it('does not render the manual backup panel for an EXPIRED source', async () => {
    stubFetch((url) => {
      if (url === '/api/sources') return jsonReply([EXPIRED_SOURCE]);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    await screen.findByText('세션 만료');
    expect(screen.queryByRole('button', { name: '수동 백업' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '지금 백업 실행' })).not.toBeInTheDocument();
  });

  // ---------- multi-child linking (preview-children -> link-children) ----------

  const PREVIEW_REPLY = {
    previewToken: 'preview-tok-1',
    children: [
      { childId: 'child-1', name: '첫째', centerName: '햇살어린이집', className: '햇님반' },
      { childId: 'child-2', name: '둘째', centerName: '달빛어린이집', className: '달반' },
    ],
  };

  it('previews children, unchecks one, links the selection, wipes credentials, and shows the success notice', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([]);
      if (url === '/api/sources/preview-children' && init.method === 'POST') return jsonReply(PREVIEW_REPLY);
      if (url === '/api/sources/link-children' && init.method === 'POST') {
        return jsonReply(
          [{ sourceId: 10, label: '우리아들', status: 'ACTIVE', lastCheckedAt: null, createdAt: null }],
          201,
        );
      }
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    await screen.findByLabelText('새 키즈노트 연동 추가 폼');

    fireEvent.change(screen.getByLabelText('키즈노트 아이디'), { target: { value: 'kids-id' } });
    const pwInput = screen.getByLabelText('키즈노트 비밀번호') as HTMLInputElement;
    fireEvent.change(pwInput, { target: { value: 'super-secret' } });
    fireEvent.click(screen.getByRole('button', { name: '자녀 목록 조회 (다자녀 선택)' }));

    // preview request carried the credentials exactly once
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/sources/preview-children' && (init as RequestInit).method === 'POST',
      );
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({
        kidsnoteUsername: 'kids-id',
        kidsnotePassword: 'super-secret',
      });
    });
    // credentials wiped immediately after the request (finally)
    await waitFor(() => expect(pwInput.value).toBe(''));
    expect((screen.getByLabelText('키즈노트 아이디') as HTMLInputElement).value).toBe('');

    // both children rendered as checkboxes
    const first = await screen.findByRole('checkbox', { name: /첫째/ });
    const second = screen.getByRole('checkbox', { name: /둘째/ });
    expect(first).toBeChecked();
    expect(second).toBeChecked();
    expect(screen.getByText(/햇살어린이집/)).toBeInTheDocument();
    expect(screen.getByText(/달빛어린이집/)).toBeInTheDocument();

    // uncheck the second child, give the first a custom display label
    fireEvent.click(second);
    expect(second).not.toBeChecked();
    fireEvent.change(screen.getByLabelText('첫째 표시 이름'), { target: { value: '우리아들' } });

    fireEvent.click(screen.getByRole('button', { name: '선택한 아이 연동' }));
    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/sources/link-children' && (init as RequestInit).method === 'POST',
      );
      expect(call).toBeDefined();
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({
        previewToken: 'preview-tok-1',
        children: [{ childId: 'child-1', label: '우리아들' }],
      });
      expect(((call![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    });
    expect(await screen.findByText('1명의 아이 연동이 완료되었습니다.')).toBeInTheDocument();
    // the selection panel is closed after success
    expect(screen.queryByRole('checkbox', { name: /첫째/ })).not.toBeInTheDocument();
  });

  it('shows the Korean INVALID_PREVIEW_TOKEN message when the one-time token is rejected', async () => {
    setXsrfCookie('tok');
    stubFetch((url, init) => {
      if (url === '/api/sources' && (init.method === 'GET' || init.method === undefined)) return jsonReply([]);
      if (url === '/api/sources/preview-children' && init.method === 'POST') return jsonReply(PREVIEW_REPLY);
      if (url === '/api/sources/link-children' && init.method === 'POST') return errorReply('INVALID_PREVIEW_TOKEN', 400);
      return jsonReply({});
    });
    renderWithProviders(<SourcesPage />);
    await screen.findByLabelText('새 키즈노트 연동 추가 폼');
    fireEvent.change(screen.getByLabelText('키즈노트 아이디'), { target: { value: 'kids-id' } });
    fireEvent.change(screen.getByLabelText('키즈노트 비밀번호'), { target: { value: 'pw' } });
    fireEvent.click(screen.getByRole('button', { name: '자녀 목록 조회 (다자녀 선택)' }));
    await screen.findByRole('checkbox', { name: /첫째/ });

    fireEvent.click(screen.getByRole('button', { name: '선택한 아이 연동' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('자녀 조회 세션이 만료되었거나 올바르지 않습니다. 다시 조회해 주세요.');
  });
});
