import { describe, expect, it, vi } from 'vitest';
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';

import { AdminPage } from './AdminPage';
import type { BatchStatusResponse, InviteCodeResponse } from '../api/types';
import {
  errorReply,
  jsonReply,
  renderWithProviders,
  setXsrfCookie,
  stubFetch,
  TEST_ADMIN,
} from '../test/testUtils';

const SUMMARY = {
  executed: true,
  startedAt: '2026-12-12T06:00:00Z',
  finishedAt: '2026-12-12T06:05:00Z',
  collection: { sourcesVisited: 2, photosCollected: 7, sourcesExpired: 0 },
  delivery: { processed: 7, succeeded: 7, failed: 0, skippedShortCircuited: 0 },
  cleanup: { stagingFilesDeleted: 7, photosForceExpired: 0 },
};

function stubAdmin(options?: {
  runStatus?: number;
  statusSequence?: BatchStatusResponse[];
  inviteStatus?: number;
  inviteList?: InviteCodeResponse[];
  deleteStatus?: number;
  deleteCode?: string;
  deleteGate?: Promise<void>;
}) {
  let statusCalls = 0;
  const sequence = options?.statusSequence ?? [{ running: false, lastSummary: null }];
  // Mutable server-side list: POST unshifts a new masked entry, DELETE removes by id.
  const inviteList = [...(options?.inviteList ?? [])];
  let nextInviteId = inviteList.reduce((max, c) => Math.max(max, c.id), 0) + 1;
  return stubFetch((url, init) => {
    const method = init.method ?? 'GET';
    if (url === '/api/admin/batch/status') {
      const status = sequence[Math.min(statusCalls, sequence.length - 1)];
      statusCalls += 1;
      return jsonReply(status);
    }
    if (url === '/api/admin/batch/run' && method === 'POST') {
      if (options?.runStatus && options.runStatus !== 202) {
        return errorReply('BATCH_ALREADY_RUNNING', options.runStatus);
      }
      return jsonReply({ status: 'STARTED' }, 202);
    }
    if (url === '/api/admin/invite-codes' && method === 'GET') {
      return jsonReply(inviteList);
    }
    if (url === '/api/admin/invite-codes' && method === 'POST') {
      if (options?.inviteStatus && options.inviteStatus !== 201) return errorReply('FORBIDDEN', options.inviteStatus);
      const plaintext = 'ABCD-EFGH-1234-XYZ';
      const entry: InviteCodeResponse = {
        id: nextInviteId++,
        codeMasked: `${plaintext.slice(0, 4)}***${plaintext.slice(-4)}`,
        used: false,
        usedBy: null,
        expiresAt: '2026-12-13T00:00:00Z',
        createdAt: '2026-12-12T00:00:00Z',
        expired: false,
      };
      inviteList.unshift(entry);
      return jsonReply(
        { code: plaintext, expiresAt: entry.expiresAt, createdAt: entry.createdAt },
        201,
      );
    }
    const deleteMatch = url.match(/^\/api\/admin\/invite-codes\/(\d+)$/);
    if (deleteMatch && method === 'DELETE') {
      const finish = () => {
        if (options?.deleteStatus && options.deleteStatus !== 204) {
          return errorReply(options.deleteCode ?? 'INVITE_CODE_ALREADY_USED', options.deleteStatus);
        }
        const id = Number(deleteMatch[1]);
        const idx = inviteList.findIndex((c) => c.id === id);
        if (idx >= 0) inviteList.splice(idx, 1);
        return { status: 204 };
      };
      return options?.deleteGate ? options.deleteGate.then(finish) : finish();
    }
    return errorReply('NOT_FOUND', 404);
  });
}

const UNUSED_CODE: InviteCodeResponse = {
  id: 21,
  codeMasked: 'DDDD***WWWW',
  used: false,
  usedBy: null,
  expiresAt: '2026-12-13T00:00:00Z',
  createdAt: '2026-12-12T00:00:00Z',
  expired: false,
};

const USED_CODE: InviteCodeResponse = {
  id: 22,
  codeMasked: 'EEEE***VVVV',
  used: true,
  usedBy: 3,
  expiresAt: '2026-12-14T00:00:00Z',
  createdAt: '2026-12-12T01:00:00Z',
  expired: false,
};

const EXPIRED_UNUSED_CODE: InviteCodeResponse = {
  id: 23,
  codeMasked: 'FFFF***UUUU',
  used: false,
  usedBy: null,
  expiresAt: '2026-01-01T00:00:00Z',
  createdAt: '2025-12-31T00:00:00Z',
  expired: true,
};

function listGetCalls(fetchMock: ReturnType<typeof stubFetch>) {
  return fetchMock.mock.calls.filter(
    ([url, init]) => url === '/api/admin/invite-codes' && (init as RequestInit | undefined)?.method !== 'POST',
  );
}

describe('AdminPage', () => {
  it('issues an invite code with a preset (24h), shows it in the session list and copies it', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAdmin();
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });

    await screen.findByText('대기 중');
    fireEvent.click(screen.getByRole('button', { name: '24시간' }));

    expect(await screen.findByText('ABCD-EFGH-1234-XYZ')).toBeInTheDocument();
    const call = fetchMock.mock.calls.find(
      ([url, init]) => url === '/api/admin/invite-codes' && (init as RequestInit).method === 'POST',
    );
    expect(call).toBeDefined();
    expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({ expiresInHours: 24 });
    expect(((call![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');

    // session-issued list + expiry shown
    expect(screen.getByLabelText('이번 세션에 발급한 초대 코드')).toHaveTextContent('만료:');
    // one-click copy
    fireEvent.click(screen.getByRole('button', { name: '복사' }));
    await act(async () => {});
    expect(writeText).toHaveBeenCalledWith('ABCD-EFGH-1234-XYZ');
    expect(await screen.findByText('초대 코드가 클립보드에 복사되었습니다.')).toBeInTheDocument();
  });

  it('issues an invite code with a custom hour value and rejects out-of-range input', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAdmin();
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await screen.findByText('대기 중');

    const form = screen.getByRole('form', { name: '초대 코드 직접 발급 폼' });
    fireEvent.change(screen.getByLabelText('직접 입력 (1~720시간)'), { target: { value: '168' } });
    fireEvent.submit(form);
    await screen.findByText('ABCD-EFGH-1234-XYZ');
    const call = fetchMock.mock.calls.find(
      ([url, init]) => url === '/api/admin/invite-codes' && (init as RequestInit).method === 'POST',
    );
    expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({ expiresInHours: 168 });

    const before = fetchMock.mock.calls.length;
    fireEvent.change(screen.getByLabelText('직접 입력 (1~720시간)'), { target: { value: '999' } });
    fireEvent.submit(form);
    expect(await screen.findByText('유효 시간은 1~720시간입니다. 다시 입력해 주세요.')).toBeInTheDocument();
    expect(fetchMock.mock.calls.length).toBe(before);
  });

  it('triggers a manual batch (202), shows inline card feedback, polls while running, then shows the last summary', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    const fetchMock = stubAdmin({
      statusSequence: [
        { running: false, lastSummary: null }, // mount
        { running: true, lastSummary: null }, // poll 1
        { running: false, lastSummary: SUMMARY }, // poll 2 -> finished
      ],
    });
    const { unmount } = renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    expect(screen.getByText('대기 중')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await act(async () => {});
    // top-of-page notice (compat) + inline feedback inside the batch card
    expect(screen.getByText(/백업 배치가 시작되었습니다 \(202 Accepted\)/)).toBeInTheDocument();
    const card = screen.getByLabelText('수동 배치 실행');
    expect(
      within(card).getByText('백업 배치가 시작되었습니다. 진행 상태를 확인하는 중입니다…'),
    ).toBeInTheDocument();
    expect(screen.getByText('실행 중')).toBeInTheDocument();
    const runCall = fetchMock.mock.calls.find(
      ([url, init]) => url === '/api/admin/batch/run' && (init as RequestInit).method === 'POST',
    );
    expect(runCall).toBeDefined();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    expect(screen.getByText('실행 중')).toBeInTheDocument();
    expect(
      within(card).getByText('백업 배치가 시작되었습니다. 진행 상태를 확인하는 중입니다…'),
    ).toBeInTheDocument();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    expect(screen.getByText('대기 중')).toBeInTheDocument();
    // finished without failures -> inline success feedback in the card
    expect(within(card).getByText('백업 배치가 완료되었습니다.')).toBeInTheDocument();
    const summary = screen.getByLabelText('마지막 배치 실행 요약');
    expect(summary).toHaveTextContent('사진 7장 수집');
    expect(summary).toHaveTextContent('성공 7건');
    expect(summary).toHaveTextContent('오류 0개');

    // unmount cleans up the polling timer: no more fetch calls afterwards
    const callsBeforeUnmount = fetchMock.mock.calls.length;
    unmount();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(10000);
    });
    expect(fetchMock.mock.calls.length).toBe(callsBeforeUnmount);
  });

  it('stops polling and shows an error when the status poll fails, and cleans up on unmount', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    let statusCalls = 0;
    const fetchMock = stubFetch((url, init) => {
      const method = init.method ?? 'GET';
      if (url === '/api/admin/batch/status') {
        statusCalls += 1;
        if (statusCalls === 1) return jsonReply({ running: false, lastSummary: null }); // mount
        return errorReply('INTERNAL_ERROR', 500); // first poll fails
      }
      if (url === '/api/admin/batch/run' && method === 'POST') return jsonReply({ status: 'STARTED' }, 202);
      return errorReply('NOT_FOUND', 404);
    });
    const { unmount } = renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    expect(screen.getByText('대기 중')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await act(async () => {});
    expect(screen.getByText('실행 중')).toBeInTheDocument();

    // first poll tick -> 500 -> polling stops, error shown (top banner + inline
    // card feedback), pill back to idle
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    const errorMessages = screen.getAllByText(/일시적인 오류가 발생했습니다/);
    expect(errorMessages.length).toBeGreaterThanOrEqual(2); // ErrorBanner + inline batchFeedback
    const card = screen.getByLabelText('수동 배치 실행');
    expect(within(card).getByText(/일시적인 오류가 발생했습니다/)).toBeInTheDocument();
    expect(screen.getByText('대기 중')).toBeInTheDocument();

    // polling was stopped: no further fetch calls even after more time
    const callsAfterError = fetchMock.mock.calls.length;
    await act(async () => {
      await vi.advanceTimersByTimeAsync(10000);
    });
    expect(fetchMock.mock.calls.length).toBe(callsAfterError);

    // unmount: timer cleaned up, no late setState / no extra calls
    unmount();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(10000);
    });
    expect(fetchMock.mock.calls.length).toBe(callsAfterError);
  });

  it('handles 409 BATCH_ALREADY_RUNNING with a notice and starts polling', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    stubAdmin({
      runStatus: 409,
      statusSequence: [{ running: true, lastSummary: null }, { running: true, lastSummary: null }],
    });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await act(async () => {});
    expect(screen.getByText(/이미 백업 배치가 실행 중입니다 \(409\)/)).toBeInTheDocument();
    const card = screen.getByLabelText('수동 배치 실행');
    expect(
      within(card).getByText('이미 백업 배치가 실행 중입니다. 진행 상태를 확인하는 중입니다…'),
    ).toBeInTheDocument();
    expect(screen.getByText('실행 중')).toBeInTheDocument();
  });

  it('loads the server-side invite code list on mount with masked codes and status badges', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAdmin({
      inviteList: [UNUSED_CODE, USED_CODE, EXPIRED_UNUSED_CODE],
    });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });

    const section = await screen.findByLabelText('발급된 초대 코드 목록');
    await within(section).findByText('DDDD***WWWW');
    // masked codes + badges + expiry timestamps are rendered
    expect(within(section).getByText('사용 가능')).toBeInTheDocument();
    expect(within(section).getByText('EEEE***VVVV')).toBeInTheDocument();
    expect(within(section).getByText('사용 완료')).toBeInTheDocument();
    expect(within(section).getByText('FFFF***UUUU')).toBeInTheDocument();
    expect(within(section).getByText('만료됨')).toBeInTheDocument();
    expect(section).toHaveTextContent('만료:');
    // the plaintext code never appears (the stub only returns masked codes)
    expect(section.textContent).not.toContain('ABCD-EFGH-1234-XYZ');
    // mount triggered GET /api/admin/invite-codes
    expect(listGetCalls(fetchMock).length).toBeGreaterThanOrEqual(1);

    // used code has NO delete button; unused (available + expired) codes do
    const items = within(section).getAllByRole('listitem');
    const usedItem = items.find((li) => li.textContent?.includes('EEEE***VVVV'));
    const unusedItem = items.find((li) => li.textContent?.includes('DDDD***WWWW'));
    const expiredItem = items.find((li) => li.textContent?.includes('FFFF***UUUU'));
    expect(usedItem).toBeDefined();
    expect(within(usedItem as HTMLElement).queryByRole('button', { name: '삭제' })).toBeNull();
    expect(within(unusedItem as HTMLElement).getByRole('button', { name: '삭제' })).toBeInTheDocument();
    expect(within(expiredItem as HTMLElement).getByRole('button', { name: '삭제' })).toBeInTheDocument();
  });

  it('deletes an unused invite code via DELETE /api/admin/invite-codes/:id and refreshes the list', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAdmin({ inviteList: [UNUSED_CODE, USED_CODE] });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });

    const section = await screen.findByLabelText('발급된 초대 코드 목록');
    const item = (await within(section).findAllByRole('listitem')).find((li) =>
      li.textContent?.includes('DDDD***WWWW'),
    ) as HTMLElement;
    fireEvent.click(within(item).getByRole('button', { name: '삭제' }));

    await waitFor(() => {
      const call = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/admin/invite-codes/21' && (init as RequestInit).method === 'DELETE',
      );
      expect(call).toBeDefined();
      // CSRF token echoed on the state-changing request
      expect(((call![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    });

    // success notice + the deleted code disappears after the list refresh
    expect(await screen.findByText('초대 코드를 삭제했습니다.')).toBeInTheDocument();
    await waitFor(() => expect(within(section).queryByText('DDDD***WWWW')).toBeNull());
    expect(within(section).getByText('EEEE***VVVV')).toBeInTheDocument();
    // the list was re-fetched after the delete (mount GET + post-delete GET)
    expect(listGetCalls(fetchMock).length).toBeGreaterThanOrEqual(2);
  });

  it('shows the Korean error banner when the delete is rejected (409 already used)', async () => {
    setXsrfCookie('tok');
    stubAdmin({
      inviteList: [{ ...UNUSED_CODE, id: 31, codeMasked: 'GGGG***TTTT' }],
      deleteStatus: 409,
      deleteCode: 'INVITE_CODE_ALREADY_USED',
    });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });

    const section = await screen.findByLabelText('발급된 초대 코드 목록');
    const item = (await within(section).findAllByRole('listitem')).find((li) =>
      li.textContent?.includes('GGGG***TTTT'),
    ) as HTMLElement;
    fireEvent.click(within(item).getByRole('button', { name: '삭제' }));

    expect(await screen.findByText('이미 사용된 초대 코드라 삭제할 수 없습니다.')).toBeInTheDocument();
    // the entry stays in the list (server rejected the delete)
    expect(within(section).getByText('GGGG***TTTT')).toBeInTheDocument();
  });

  it('prevents duplicate delete clicks while a delete is in flight (deletingId)', async () => {
    setXsrfCookie('tok');
    let releaseDelete: () => void = () => {};
    const deleteGate = new Promise<void>((resolve) => {
      releaseDelete = resolve;
    });
    const fetchMock = stubAdmin({ inviteList: [UNUSED_CODE], deleteGate });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });

    const section = await screen.findByLabelText('발급된 초대 코드 목록');
    const item = (await within(section).findAllByRole('listitem')).find((li) =>
      li.textContent?.includes('DDDD***WWWW'),
    ) as HTMLElement;
    const deleteButton = within(item).getByRole('button', { name: '삭제' });
    fireEvent.click(deleteButton);

    // while the DELETE is pending the button is disabled and shows progress
    const pendingButton = await within(item).findByRole('button', { name: '삭제 중…' });
    expect(pendingButton).toBeDisabled();
    fireEvent.click(pendingButton); // must be a no-op
    await act(async () => {});
    const deleteCalls = fetchMock.mock.calls.filter(
      ([url, init]) => url === '/api/admin/invite-codes/21' && (init as RequestInit).method === 'DELETE',
    );
    expect(deleteCalls.length).toBe(1);

    releaseDelete();
    expect(await screen.findByText('초대 코드를 삭제했습니다.')).toBeInTheDocument();
  });

  it('refreshes the server list after issuing a new invite code', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubAdmin({ inviteList: [USED_CODE] });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await screen.findByText('대기 중');
    const section = await screen.findByLabelText('발급된 초대 코드 목록');
    await within(section).findByText('EEEE***VVVV');
    const getsBefore = listGetCalls(fetchMock).length;

    fireEvent.click(screen.getByRole('button', { name: '24시간' }));

    // the freshly issued code shows up masked in the server list (plaintext stays in the session list only)
    await within(section).findByText('ABCD***-XYZ');
    expect(screen.getByText('ABCD-EFGH-1234-XYZ')).toBeInTheDocument();
    await waitFor(() => expect(listGetCalls(fetchMock).length).toBeGreaterThan(getsBefore));
  });

  it('sends no request body when the since date is empty (legacy POST /api/admin/batch/run)', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    const fetchMock = stubAdmin();
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    expect(screen.getByText('대기 중')).toBeInTheDocument();

    // the date input exists but stays empty; no 초기화 button while empty
    const dateInput = screen.getByLabelText('수집 시작일 (선택 · KST 기준)') as HTMLInputElement;
    expect(dateInput).toHaveValue('');
    expect(screen.queryByRole('button', { name: '초기화' })).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await act(async () => {});

    const runCall = fetchMock.mock.calls.find(
      ([url, init]) => url === '/api/admin/batch/run' && (init as RequestInit).method === 'POST',
    );
    expect(runCall).toBeDefined();
    expect((runCall![1] as RequestInit).body).toBeUndefined();
    expect(((runCall![1] as RequestInit).headers as Record<string, string>)['Content-Type']).toBeUndefined();
  });

  it('sends {"sinceDate":"2026-04-01"} when a since date is entered, and 초기화 clears it', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    const fetchMock = stubAdmin();
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    expect(screen.getByText('대기 중')).toBeInTheDocument();

    const dateInput = screen.getByLabelText('수집 시작일 (선택 · KST 기준)') as HTMLInputElement;
    fireEvent.change(dateInput, { target: { value: '2026-04-01' } });
    expect(dateInput).toHaveValue('2026-04-01');

    // 초기화 button appears only while a date is set and clears it
    const clearButton = screen.getByRole('button', { name: '초기화' });
    fireEvent.click(clearButton);
    expect(dateInput).toHaveValue('');
    expect(screen.queryByRole('button', { name: '초기화' })).toBeNull();

    // re-enter the date and trigger: the body carries sinceDate
    fireEvent.change(dateInput, { target: { value: '2026-04-01' } });
    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await act(async () => {});

    const runCall = fetchMock.mock.calls.find(
      ([url, init]) => url === '/api/admin/batch/run' && (init as RequestInit).method === 'POST',
    );
    expect(runCall).toBeDefined();
    expect(JSON.parse((runCall![1] as RequestInit).body as string)).toEqual({ sinceDate: '2026-04-01' });
    expect(((runCall![1] as RequestInit).headers as Record<string, string>)['Content-Type']).toBe('application/json');
  });

  it('shows an inline error feedback and a red 오류 N개 in the summary when the finished batch had failures', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    const SUMMARY_FAILED = {
      ...SUMMARY,
      collection: { sourcesVisited: 2, photosCollected: 5, sourcesExpired: 0, sourcesFailed: 2 },
      delivery: { processed: 5, succeeded: 4, failed: 1, skippedShortCircuited: 0 },
    };
    stubAdmin({
      statusSequence: [
        { running: false, lastSummary: null }, // mount
        { running: true, lastSummary: null }, // poll 1
        { running: false, lastSummary: SUMMARY_FAILED }, // poll 2 -> finished with failures
      ],
    });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    const card = screen.getByLabelText('수동 배치 실행');
    // no feedback before the run starts
    expect(within(card).queryByText(/진행 상태를 확인하는 중/)).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await act(async () => {});
    // inline "started" feedback visible inside the card (no scrolling to the top banner)
    expect(
      within(card).getByText('백업 배치가 시작되었습니다. 진행 상태를 확인하는 중입니다…'),
    ).toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    // finished with failures -> inline error feedback inside the card
    expect(
      within(card).getByText('백업 배치가 완료되었으나 일부 오류가 발생했습니다. 아래 실행 결과를 확인해 주세요.'),
    ).toBeInTheDocument();
    // the summary lists 오류 2개 highlighted in red
    const summary = within(card).getByLabelText('마지막 배치 실행 요약');
    const errorCount = within(summary).getByText('오류 2개');
    expect(errorCount).toBeInTheDocument();
    expect(errorCount.className).toContain('text-red-600');
    expect(summary).toHaveTextContent('실패 1건');
  });

  it('auto-starts polling on mount when a batch is already running (reload case)', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    const fetchMock = stubAdmin({
      statusSequence: [
        { running: true, lastSummary: null }, // mount -> already running
        { running: true, lastSummary: null }, // poll 1
        { running: false, lastSummary: SUMMARY }, // poll 2 -> finished
      ],
    });
    renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    expect(screen.getByText('실행 중')).toBeInTheDocument();
    const statusCallsAfterMount = fetchMock.mock.calls.filter(([url]) => url === '/api/admin/batch/status').length;
    expect(statusCallsAfterMount).toBe(1);

    // no button was clicked, yet the mount-time running state drives polling
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    expect(screen.getByText('실행 중')).toBeInTheDocument();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    const statusCalls = fetchMock.mock.calls.filter(([url]) => url === '/api/admin/batch/status').length;
    expect(statusCalls).toBe(3); // mount + 2 auto poll ticks without any click
    expect(screen.getByText('대기 중')).toBeInTheDocument();
    const card = screen.getByLabelText('수동 배치 실행');
    expect(within(card).getByText('백업 배치가 완료되었습니다.')).toBeInTheDocument();
    expect(within(card).getByLabelText('마지막 배치 실행 요약')).toHaveTextContent('오류 0개');
  });
});
