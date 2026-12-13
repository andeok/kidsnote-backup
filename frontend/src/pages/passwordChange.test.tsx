import { describe, expect, it } from 'vitest';
import { fireEvent, screen, waitFor } from '@testing-library/react';

import { PasswordChangeCard } from '../components/PasswordChangeCard';
import { errorReply, renderWithProviders, setXsrfCookie, stubFetch } from '../test/testUtils';

const CURRENT = 'old-pass-123';
const NEXT = 'brand-new-pass-456';

function fill(current: string, next: string, confirm: string) {
  const currentInput = screen.getByLabelText('현재 비밀번호') as HTMLInputElement;
  const newInput = screen.getByLabelText('새 비밀번호') as HTMLInputElement;
  const confirmInput = screen.getByLabelText('새 비밀번호 확인') as HTMLInputElement;
  fireEvent.change(currentInput, { target: { value: current } });
  fireEvent.change(newInput, { target: { value: next } });
  fireEvent.change(confirmInput, { target: { value: confirm } });
  return { currentInput, newInput, confirmInput };
}

function putCalls(fetchMock: ReturnType<typeof stubFetch>) {
  return fetchMock.mock.calls.filter(
    ([url, init]) => url === '/api/me/password' && (init as RequestInit).method === 'PUT',
  );
}

describe('PasswordChangeCard', () => {
  it('renders accessible password inputs with proper autocomplete and the length hint', () => {
    stubFetch(() => ({ status: 204 }));
    renderWithProviders(<PasswordChangeCard />);
    const current = screen.getByLabelText('현재 비밀번호');
    const next = screen.getByLabelText('새 비밀번호');
    const confirm = screen.getByLabelText('새 비밀번호 확인');
    for (const input of [current, next, confirm]) expect(input).toHaveAttribute('type', 'password');
    expect(current).toHaveAttribute('autocomplete', 'current-password');
    expect(next).toHaveAttribute('autocomplete', 'new-password');
    expect(confirm).toHaveAttribute('autocomplete', 'new-password');
    expect(screen.getByText('8자 이상 100자 이하로 입력해 주세요.')).toBeInTheDocument();
  });

  it('calls PUT /api/me/password with CSRF, clears all inputs and shows success', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch(() => ({ status: 204 }));
    renderWithProviders(<PasswordChangeCard />);

    const { currentInput, newInput, confirmInput } = fill(CURRENT, NEXT, NEXT);
    fireEvent.click(screen.getByRole('button', { name: '비밀번호 변경' }));

    expect(await screen.findByText('비밀번호가 변경되었습니다.')).toBeInTheDocument();
    const calls = putCalls(fetchMock);
    expect(calls).toHaveLength(1);
    const init = calls[0][1] as RequestInit;
    expect(JSON.parse(init.body as string)).toEqual({ currentPassword: CURRENT, newPassword: NEXT });
    expect((init.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    expect(currentInput.value).toBe('');
    expect(newInput.value).toBe('');
    expect(confirmInput.value).toBe('');
  });

  it('does not call the API when the confirmation does not match', async () => {
    const fetchMock = stubFetch(() => ({ status: 204 }));
    renderWithProviders(<PasswordChangeCard />);

    fill(CURRENT, NEXT, 'different-pass-789');
    fireEvent.click(screen.getByRole('button', { name: '비밀번호 변경' }));

    expect(await screen.findByText('새 비밀번호와 확인 값이 일치하지 않습니다.')).toBeInTheDocument();
    expect(putCalls(fetchMock)).toHaveLength(0);
  });

  it('does not call the API when the new password is too short', async () => {
    const fetchMock = stubFetch(() => ({ status: 204 }));
    renderWithProviders(<PasswordChangeCard />);

    fill(CURRENT, 'short7!', 'short7!');
    fireEvent.click(screen.getByRole('button', { name: '비밀번호 변경' }));

    expect(
      await screen.findByText('새 비밀번호는 8자 이상 100자 이하로 입력해 주세요.'),
    ).toBeInTheDocument();
    expect(putCalls(fetchMock)).toHaveLength(0);
  });

  it('shows the Korean message on INVALID_CURRENT_PASSWORD and wipes the inputs', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch(() => errorReply('INVALID_CURRENT_PASSWORD', 400));
    renderWithProviders(<PasswordChangeCard />);

    const { currentInput, newInput, confirmInput } = fill('wrong-pass-999', NEXT, NEXT);
    fireEvent.click(screen.getByRole('button', { name: '비밀번호 변경' }));

    expect(await screen.findByText('현재 비밀번호가 일치하지 않습니다.')).toBeInTheDocument();
    expect(putCalls(fetchMock)).toHaveLength(1);
    await waitFor(() => expect(currentInput.value).toBe(''));
    expect(newInput.value).toBe('');
    expect(confirmInput.value).toBe('');
    expect(screen.queryByText('비밀번호가 변경되었습니다.')).not.toBeInTheDocument();
  });
});
