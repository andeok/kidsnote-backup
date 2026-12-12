import { describe, expect, it, vi } from 'vitest';
import { act, fireEvent, screen } from '@testing-library/react';

import { AdminPage } from './AdminPage';
import type { BatchStatusResponse } from '../api/types';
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
}) {
  let statusCalls = 0;
  const sequence = options?.statusSequence ?? [{ running: false, lastSummary: null }];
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
    if (url === '/api/admin/invite-codes' && method === 'POST') {
      if (options?.inviteStatus && options.inviteStatus !== 201) return errorReply('FORBIDDEN', options.inviteStatus);
      return jsonReply(
        { code: 'ABCD-EFGH-1234-XYZ', expiresAt: '2026-12-13T00:00:00Z', createdAt: '2026-12-12T00:00:00Z' },
        201,
      );
    }
    return errorReply('NOT_FOUND', 404);
  });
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

  it('triggers a manual batch (202), polls while running, then shows the last summary', async () => {
    vi.useFakeTimers();
    setXsrfCookie('tok');
    const fetchMock = stubAdmin({
      statusSequence: [
        { running: false, lastSummary: null }, // mount
        { running: true, lastSummary: null }, // after trigger
        { running: true, lastSummary: null }, // poll 1
        { running: false, lastSummary: SUMMARY }, // poll 2 -> finished
      ],
    });
    const { unmount } = renderWithProviders(<AdminPage />, { user: TEST_ADMIN });
    await act(async () => {});
    expect(screen.getByText('대기 중')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '지금 백업 실행' }));
    await act(async () => {});
    expect(screen.getByText(/백업 배치가 시작되었습니다/)).toBeInTheDocument();
    expect(screen.getByText('실행 중')).toBeInTheDocument();
    const runCall = fetchMock.mock.calls.find(
      ([url, init]) => url === '/api/admin/batch/run' && (init as RequestInit).method === 'POST',
    );
    expect(runCall).toBeDefined();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    expect(screen.getByText('실행 중')).toBeInTheDocument();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    expect(screen.getByText('대기 중')).toBeInTheDocument();
    const summary = screen.getByLabelText('마지막 배치 실행 요약');
    expect(summary).toHaveTextContent('사진 7장 수집');
    expect(summary).toHaveTextContent('성공 7건');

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
        if (statusCalls <= 2) return jsonReply({ running: statusCalls === 2, lastSummary: null });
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

    // first poll tick -> 500 -> polling stops, error shown, pill back to idle
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2500);
    });
    expect(screen.getByText(/일시적인 오류가 발생했습니다/)).toBeInTheDocument();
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
    expect(screen.getByText(/이미 백업 배치가 실행 중입니다/)).toBeInTheDocument();
    expect(screen.getByText('실행 중')).toBeInTheDocument();
  });
});
