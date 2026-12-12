import { NavLink, Outlet } from 'react-router-dom';

import { useAuth } from '../auth/AuthContext';

function HomeIcon() {
  return (
    <svg viewBox="0 0 24 24" className="h-6 w-6" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
      <path d="M3 10.5 12 3l9 7.5" strokeLinecap="round" strokeLinejoin="round" />
      <path d="M5 9.5V21h14V9.5" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}

function KidsnoteIcon() {
  return (
    <svg viewBox="0 0 24 24" className="h-6 w-6" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
      <rect x="3" y="5" width="18" height="14" rx="2" />
      <circle cx="12" cy="12" r="3.5" />
      <path d="M8 5l1.5-2h5L16 5" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}

function ChannelIcon() {
  return (
    <svg viewBox="0 0 24 24" className="h-6 w-6" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
      <path d="M12 3v12" strokeLinecap="round" />
      <path d="m7 10 5 5 5-5" strokeLinecap="round" strokeLinejoin="round" />
      <path d="M4 21h16" strokeLinecap="round" />
    </svg>
  );
}

function AdminIcon() {
  return (
    <svg viewBox="0 0 24 24" className="h-6 w-6" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
      <path d="M12 3 4 6v5c0 5 3.4 8.4 8 10 4.6-1.6 8-5 8-10V6l-8-3z" strokeLinejoin="round" />
      <path d="m9 12 2 2 4-4" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}

/**
 * App shell: slim top header (service name, current user, logout) + centered
 * max-width content + fixed bottom tab navigation for one-handed mobile use.
 */
export function Layout() {
  const { user, logout } = useAuth();

  const tabs = [
    { to: '/', label: '대시보드', icon: <HomeIcon />, end: true },
    { to: '/sources', label: '키즈노트', icon: <KidsnoteIcon />, end: false },
    { to: '/targets', label: '백업채널', icon: <ChannelIcon />, end: false },
    ...(user?.role === 'ADMIN'
      ? [{ to: '/admin', label: '관리자', icon: <AdminIcon />, end: false }]
      : []),
  ];

  return (
    <div className="flex min-h-dvh flex-col">
      <header className="sticky top-0 z-40 border-b border-slate-200 bg-white/95 backdrop-blur">
        <div className="mx-auto flex h-14 w-full max-w-2xl items-center justify-between px-4">
          <span className="text-base font-bold text-brand-700">키즈노트 자동 백업</span>
          <div className="flex items-center gap-2">
            {user && (
              <span className="max-w-32 truncate text-sm text-slate-600" aria-label="로그인한 사용자">
                {user.username}
              </span>
            )}
            <button
              type="button"
              onClick={() => void logout()}
              className="min-h-11 rounded-lg px-3 text-sm font-semibold text-slate-600 hover:bg-slate-100"
            >
              로그아웃
            </button>
          </div>
        </div>
      </header>

      <main className="mx-auto w-full max-w-2xl flex-1 px-4 pt-4 pb-28">
        <Outlet />
      </main>

      <nav
        aria-label="주요 메뉴"
        className="safe-area-bottom fixed inset-x-0 bottom-0 z-40 border-t border-slate-200 bg-white"
      >
        <div className="mx-auto flex w-full max-w-2xl">
          {tabs.map((tab) => (
            <NavLink
              key={tab.to}
              to={tab.to}
              end={tab.end}
              aria-label={tab.label}
              className={({ isActive }) =>
                `flex min-h-14 flex-1 flex-col items-center justify-center gap-0.5 text-xs font-semibold ${
                  isActive ? 'text-brand-600' : 'text-slate-500'
                }`
              }
            >
              {tab.icon}
              <span>{tab.label}</span>
            </NavLink>
          ))}
        </div>
      </nav>
    </div>
  );
}
