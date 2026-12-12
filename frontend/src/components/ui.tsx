import { useEffect, useState, type ReactNode } from 'react';

/** Centered full-area loading spinner. */
export function Spinner({ label = '로딩 중' }: { label?: string }) {
  return (
    <div className="flex items-center justify-center py-16" role="status" aria-label={label}>
      <div
        className="h-10 w-10 animate-spin rounded-full border-4 border-brand-200 border-t-brand-600"
        aria-hidden="true"
      />
      <span className="sr-only">{label}</span>
    </div>
  );
}

/** Skeleton placeholder block while data loads. */
export function Skeleton({ className = '' }: { className?: string }) {
  return <div className={`animate-pulse rounded-lg bg-slate-200 ${className}`} aria-hidden="true" />;
}

/** Inline error banner (accessible live region). */
export function ErrorBanner({ message, onDismiss }: { message: string; onDismiss?: () => void }) {
  if (!message) return null;
  return (
    <div
      role="alert"
      className="flex items-start justify-between gap-3 rounded-lg border border-red-300 bg-red-50 px-4 py-3 text-sm text-red-800"
    >
      <span>{message}</span>
      {onDismiss && (
        <button
          type="button"
          onClick={onDismiss}
          aria-label="오류 메시지 닫기"
          className="min-h-11 min-w-11 shrink-0 rounded text-red-500 hover:text-red-700"
        >
          ×
        </button>
      )}
    </div>
  );
}

/** Inline success/info banner. */
export function InfoBanner({ message, tone = 'green' }: { message: string; tone?: 'green' | 'blue' }) {
  if (!message) return null;
  const cls =
    tone === 'green'
      ? 'border-green-300 bg-green-50 text-green-800'
      : 'border-blue-300 bg-blue-50 text-blue-800';
  return (
    <div role="status" className={`rounded-lg border px-4 py-3 text-sm ${cls}`}>
      {message}
    </div>
  );
}

const STATUS_STYLES: Record<string, string> = {
  ACTIVE: 'bg-green-100 text-green-800 border-green-300',
  EXPIRED: 'bg-red-100 text-red-800 border-red-300',
  PAUSED: 'bg-slate-200 text-slate-700 border-slate-300',
  AUTH_FAILED: 'bg-red-100 text-red-800 border-red-300',
  QUOTA_FULL: 'bg-amber-100 text-amber-800 border-amber-300',
};

const STATUS_LABELS: Record<string, string> = {
  ACTIVE: '정상',
  EXPIRED: '세션 만료',
  PAUSED: '일시정지',
  AUTH_FAILED: '인증 실패',
  QUOTA_FULL: '용량 부족',
};

/** Colored status badge (source/target status). */
export function StatusBadge({ status }: { status: string }) {
  const style = STATUS_STYLES[status] ?? 'bg-slate-100 text-slate-700 border-slate-300';
  const label = STATUS_LABELS[status] ?? status;
  return (
    <span className={`inline-block rounded-full border px-2.5 py-1 text-xs font-semibold ${style}`}>
      {label}
    </span>
  );
}

/** Labeled form field wrapper. */
export function Field({
  label,
  htmlFor,
  hint,
  children,
}: {
  label: string;
  htmlFor: string;
  hint?: string;
  children: ReactNode;
}) {
  return (
    <div className="flex flex-col gap-1.5">
      <label htmlFor={htmlFor} className="text-sm font-semibold text-slate-800">
        {label}
      </label>
      {children}
      {hint && <p className="text-xs text-slate-500">{hint}</p>}
    </div>
  );
}

export const inputClass =
  'min-h-11 w-full rounded-lg border border-slate-300 bg-white px-3 py-2 text-base text-slate-900 placeholder:text-slate-400 focus:border-brand-500 focus:outline-none focus:ring-2 focus:ring-brand-200';

export const buttonPrimary =
  'min-h-11 rounded-lg bg-brand-600 px-4 py-2 text-base font-semibold text-white transition hover:bg-brand-700 disabled:cursor-not-allowed disabled:opacity-50';

export const buttonSecondary =
  'min-h-11 rounded-lg border border-slate-300 bg-white px-4 py-2 text-base font-semibold text-slate-700 transition hover:bg-slate-100 disabled:cursor-not-allowed disabled:opacity-50';

export const buttonDanger =
  'min-h-11 rounded-lg border border-red-300 bg-white px-4 py-2 text-base font-semibold text-red-600 transition hover:bg-red-50 disabled:cursor-not-allowed disabled:opacity-50';

/** Simple modal dialog with backdrop + Escape handling. */
export function Modal({
  title,
  onClose,
  children,
}: {
  title: string;
  onClose: () => void;
  children: ReactNode;
}) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [onClose]);

  return (
    <div
      className="fixed inset-0 z-50 flex items-end justify-center bg-black/50 sm:items-center"
      onClick={onClose}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label={title}
        className="w-full max-w-lg rounded-t-2xl bg-white p-5 shadow-xl safe-area-bottom sm:rounded-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="mb-4 flex items-center justify-between">
          <h2 className="text-lg font-bold text-slate-900">{title}</h2>
          <button
            type="button"
            onClick={onClose}
            aria-label="닫기"
            className="min-h-11 min-w-11 rounded-lg text-2xl leading-none text-slate-500 hover:bg-slate-100"
          >
            ×
          </button>
        </div>
        {children}
      </div>
    </div>
  );
}

/**
 * Two-step delete confirmation: the first press arms the button
 * ("정말 삭제할까요?"), the second press confirms.
 */
export function ConfirmButton({
  label,
  confirmLabel = '정말 삭제할까요? 확인을 누르면 되돌릴 수 없습니다.',
  onConfirm,
  disabled,
}: {
  label: string;
  confirmLabel?: string;
  onConfirm: () => void;
  disabled?: boolean;
}) {
  const [armed, setArmed] = useState(false);
  useEffect(() => {
    if (!armed) return;
    const t = setTimeout(() => setArmed(false), 4000);
    return () => clearTimeout(t);
  }, [armed]);

  if (!armed) {
    return (
      <button
        type="button"
        className={buttonDanger}
        disabled={disabled}
        onClick={() => setArmed(true)}
      >
        {label}
      </button>
    );
  }
  return (
    <button
      type="button"
      className="min-h-11 rounded-lg bg-red-600 px-4 py-2 text-base font-semibold text-white hover:bg-red-700 disabled:cursor-not-allowed disabled:opacity-50"
      disabled={disabled}
      onClick={() => {
        setArmed(false);
        onConfirm();
      }}
    >
      {confirmLabel}
    </button>
  );
}

/** Toggle switch (role="switch") for subscription toggles. */
export function ToggleSwitch({
  checked,
  onChange,
  disabled,
  label,
}: {
  checked: boolean;
  onChange: (next: boolean) => void;
  disabled?: boolean;
  label: string;
}) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={label}
      disabled={disabled}
      onClick={() => onChange(!checked)}
      className={`relative min-h-11 min-w-11 rounded-lg p-1.5 transition disabled:cursor-not-allowed disabled:opacity-50 ${
        checked ? 'bg-brand-600' : 'bg-slate-300'
      }`}
    >
      <span
        aria-hidden="true"
        className={`block h-6 w-10 rounded-full bg-white shadow transition-transform ${
          checked ? 'translate-x-4' : 'translate-x-0'
        }`}
      />
    </button>
  );
}
