import { describe, expect, it } from 'vitest';
import { fireEvent, screen, waitFor } from '@testing-library/react';

import { AlertWebhookCard } from '../components/AlertWebhookCard';
import {
  errorReply,
  jsonReply,
  renderWithProviders,
  setXsrfCookie,
  stubFetch,
} from '../test/testUtils';

const DISCORD_WEBHOOK = 'https://discord.com/api/webhooks/123/SECRET-TOKEN-abc';

const NOT_CONFIGURED = { configured: false, provider: null };
const DISCORD_CONFIGURED = { configured: true, provider: 'DISCORD' as const };

describe('AlertWebhookCard', () => {
  it('shows the 미설정 badge and the messenger guide when nothing is configured', async () => {
    stubFetch((url) => {
      if (url === '/api/me/alert-webhook') return jsonReply(NOT_CONFIGURED);
      return jsonReply({});
    });
    renderWithProviders(<AlertWebhookCard />);
    const card = await screen.findByLabelText('만료·오류 알림 설정');
    expect(card).toHaveTextContent('미설정');
    expect(card).toHaveTextContent('Discord');
    expect(card).toHaveTextContent('카카오톡은 영구 웹훅을 제공하지 않아');
    // no test/clear buttons while unconfigured
    expect(screen.queryByRole('button', { name: '테스트 알림 보내기' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '해제' })).not.toBeInTheDocument();
    // the webhook input is a password field that never autocompletes
    const input = screen.getByLabelText('웹훅 URL') as HTMLInputElement;
    expect(input).toHaveAttribute('type', 'password');
    expect(input).toHaveAttribute('autocomplete', 'off');
  });

  it('saves the webhook, shows the 설정됨 badge, and wipes the input immediately', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/me/alert-webhook' && (init.method === 'GET' || init.method === undefined)) {
        return jsonReply(NOT_CONFIGURED);
      }
      if (url === '/api/me/alert-webhook' && init.method === 'PUT') return jsonReply(DISCORD_CONFIGURED);
      return jsonReply({});
    });
    renderWithProviders(<AlertWebhookCard />);

    const input = (await screen.findByLabelText('웹훅 URL')) as HTMLInputElement;
    fireEvent.change(input, { target: { value: DISCORD_WEBHOOK } });
    fireEvent.click(screen.getByRole('button', { name: '저장' }));

    await waitFor(() => {
      const putCall = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/me/alert-webhook' && (init as RequestInit).method === 'PUT',
      );
      expect(putCall).toBeDefined();
      expect(JSON.parse((putCall![1] as RequestInit).body as string)).toEqual({
        webhookUrl: DISCORD_WEBHOOK,
      });
      expect(((putCall![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    });
    // the plaintext is wiped from the input right after saving (finally)
    await waitFor(() => expect(input.value).toBe(''));
    // badge switched to 설정됨 · Discord, test/clear buttons appeared
    expect(await screen.findByText('설정됨 · Discord')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '테스트 알림 보내기' })).toBeEnabled();
    expect(screen.getByRole('button', { name: '해제' })).toBeEnabled();
    expect(await screen.findByText('Discord 알림 웹훅이 저장되었습니다.')).toBeInTheDocument();
  });

  it('shows the mapped Korean error on an invalid URL and still wipes the input', async () => {
    setXsrfCookie('tok');
    stubFetch((url, init) => {
      if (url === '/api/me/alert-webhook' && (init.method === 'GET' || init.method === undefined)) {
        return jsonReply(NOT_CONFIGURED);
      }
      if (url === '/api/me/alert-webhook' && init.method === 'PUT') {
        return errorReply('INVALID_WEBHOOK_URL', 400);
      }
      return jsonReply({});
    });
    renderWithProviders(<AlertWebhookCard />);

    const input = (await screen.findByLabelText('웹훅 URL')) as HTMLInputElement;
    fireEvent.change(input, { target: { value: 'http://169.254.169.254/hook' } });
    fireEvent.click(screen.getByRole('button', { name: '저장' }));

    expect(
      await screen.findByText('웹훅 URL이 올바르지 않거나 허용되지 않습니다. https 주소인지 확인해 주세요.'),
    ).toBeInTheDocument();
    await waitFor(() => expect(input.value).toBe(''));
    // still unconfigured
    expect(screen.getByText('미설정')).toBeInTheDocument();
  });

  it('sends a test alert through POST /test and reports the provider', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/me/alert-webhook' && (init.method === 'GET' || init.method === undefined)) {
        return jsonReply(DISCORD_CONFIGURED);
      }
      if (url === '/api/me/alert-webhook/test' && init.method === 'POST') {
        return jsonReply({ status: 'SENT', provider: 'DISCORD' });
      }
      return jsonReply({});
    });
    renderWithProviders(<AlertWebhookCard />);

    fireEvent.click(await screen.findByRole('button', { name: '테스트 알림 보내기' }));
    await waitFor(() => {
      const postCall = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/me/alert-webhook/test' && (init as RequestInit).method === 'POST',
      );
      expect(postCall).toBeDefined();
      expect(((postCall![1] as RequestInit).headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok');
    });
    expect(await screen.findByText('Discord(으)로 테스트 알림을 보냈습니다.')).toBeInTheDocument();
  });

  it('shows the mapped error when the test dispatch fails (502 ALERT_WEBHOOK_FAILED)', async () => {
    setXsrfCookie('tok');
    stubFetch((url, init) => {
      if (url === '/api/me/alert-webhook' && (init.method === 'GET' || init.method === undefined)) {
        return jsonReply(DISCORD_CONFIGURED);
      }
      if (url === '/api/me/alert-webhook/test' && init.method === 'POST') {
        return errorReply('ALERT_WEBHOOK_FAILED', 502);
      }
      return jsonReply({});
    });
    renderWithProviders(<AlertWebhookCard />);

    fireEvent.click(await screen.findByRole('button', { name: '테스트 알림 보내기' }));
    expect(
      await screen.findByText('알림 발송에 실패했습니다. 웹훅 URL과 메신저 설정을 확인해 주세요.'),
    ).toBeInTheDocument();
  });

  it('clears the webhook with an empty PUT and returns to 미설정', async () => {
    setXsrfCookie('tok');
    const fetchMock = stubFetch((url, init) => {
      if (url === '/api/me/alert-webhook' && (init.method === 'GET' || init.method === undefined)) {
        return jsonReply(DISCORD_CONFIGURED);
      }
      if (url === '/api/me/alert-webhook' && init.method === 'PUT') return jsonReply(NOT_CONFIGURED);
      return jsonReply({});
    });
    renderWithProviders(<AlertWebhookCard />);

    fireEvent.click(await screen.findByRole('button', { name: '해제' }));
    await waitFor(() => {
      const putCall = fetchMock.mock.calls.find(
        ([url, init]) => url === '/api/me/alert-webhook' && (init as RequestInit).method === 'PUT',
      );
      expect(putCall).toBeDefined();
      expect(JSON.parse((putCall![1] as RequestInit).body as string)).toEqual({ webhookUrl: '' });
    });
    expect(await screen.findByText('미설정')).toBeInTheDocument();
    expect(await screen.findByText('알림 웹훅이 해제되었습니다.')).toBeInTheDocument();
  });
});
