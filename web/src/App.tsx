import React, { Suspense, lazy, useCallback, useEffect, useRef, useState } from 'react';
import {
  Briefcase,
  Compass,
  HardDrive,
  KeyRound,
  LogOut,
  Play,
  Tv,
  X,
  type LucideIcon,
} from 'lucide-react';
import {
  api,
  ApiError,
  getStoredToken,
  setStoredToken,
  subscribeAuthRequired,
} from './lib/api';
import { useProjector } from './hooks/useProjector';
import { useSpace } from './hooks/useSpace';
import { AuthGate } from './components/AuthGate';
import { MiniPlayerBar } from './components/MiniPlayerBar';
import { ItemDetailModal, type DetailTarget } from './components/ItemDetailModal';
import type { WebPlaybackStopSnapshot, WebPlayerTarget } from './components/WebVideoPlayer';
import { WatchPage } from './pages/WatchPage';
import { RemotePage } from './pages/RemotePage';
import { DiscoverPage } from './pages/DiscoverPage';
import { SpacePage } from './pages/SpacePage';
import { isJobsPath, jobsUrlForProfile, profileFromLocation } from './lib/jobsRoute';
import type { WhoAmIResponse } from './types/api';

const JobsPage = lazy(() => import('./pages/JobsPage'));

const WebVideoPlayer = lazy(() =>
  import('./components/WebVideoPlayer').then((m) => ({ default: m.WebVideoPlayer })),
);

type AppTab = 'watch' | 'remote' | 'discover' | 'space' | 'jobs';

const BASE_PATH = '/pc/watch';

function inviteCodeFromPath(pathname: string): string | null {
  const clean = pathname.replace(/\/+$/, '');
  const m = /(?:^|\/pc|\/pc\/watch)\/invite\/([^/]+)$/.exec(clean);
  if (!m?.[1]) return null;
  try {
    return decodeURIComponent(m[1]).trim() || null;
  } catch {
    return m[1].trim() || null;
  }
}

function isLoginPath(pathname: string): boolean {
  const clean = pathname.replace(/\/+$/, '');
  return clean === '/login' || clean === '/pc/login' || clean === '/pc/watch/login';
}

function tabFromPath(pathname: string): AppTab {
  const clean = pathname.replace(/\/+$/, '');
  if (clean.endsWith('/remote')) return 'remote';
  if (clean.endsWith('/discover')) return 'discover';
  if (clean.endsWith('/space')) return 'space';
  // /jobs, /pc/jobs, /pc/watch/jobs, plus /jobs/{profile} variants (e.g. /jobs/amrita).
  if (isJobsPath(clean)) return 'jobs';
  return 'watch';
}

// Last jobs URL (path + ?query) seen before leaving the Jobs tab, so coming back keeps the profile.
let lastJobsUrl: string | null = null;

function pathForTab(tab: AppTab): string {
  if (tab === 'jobs') {
    // Keep the short /jobs (Cloudflare root) or /pc/jobs (tailnet) URL the user arrived on,
    // including a profile suffix such as /jobs/amrita.
    const { pathname, search } = window.location;
    if (isJobsPath(pathname)) return jobsUrlForProfile(pathname, search, profileFromLocation(pathname, search));
    if (lastJobsUrl) return lastJobsUrl;
    return `${BASE_PATH}/jobs`;
  }
  return tab === 'watch' ? `${BASE_PATH}/` : `${BASE_PATH}/${tab}`;
}

const NAV_ITEMS: { id: AppTab; label: string; icon: LucideIcon }[] = [
  { id: 'watch', label: 'Watch', icon: Play },
  { id: 'remote', label: 'Remote', icon: Tv },
  { id: 'discover', label: 'Discover', icon: Compass },
  { id: 'space', label: 'Space', icon: HardDrive },
  { id: 'jobs', label: 'Jobs', icon: Briefcase },
];

export const App: React.FC = () => {
  const [inviteCode, setInviteCode] = useState<string | null>(() =>
    inviteCodeFromPath(window.location.pathname),
  );
  const [authState, setAuthState] = useState<'checking' | 'ready' | 'needs_token'>(() =>
    inviteCodeFromPath(window.location.pathname) || isLoginPath(window.location.pathname)
      ? 'needs_token'
      : 'checking',
  );
  const [authMsg, setAuthMsg] = useState<string | null>(null);
  const [whoami, setWhoami] = useState<WhoAmIResponse | null>(null);

  const [tab, setTab] = useState<AppTab>(() => tabFromPath(window.location.pathname));
  const [detailTarget, setDetailTarget] = useState<DetailTarget | null>(null);
  const [playerTarget, setPlayerTarget] = useState<WebPlayerTarget | null>(null);
  const [latestStopSnapshot, setLatestStopSnapshot] = useState<WebPlaybackStopSnapshot | null>(null);
  const returnDetailRef = useRef<DetailTarget | null>(null);
  const [toast, setToast] = useState<string | null>(null);

  const notify = useCallback((msg: string) => {
    setToast(msg);
    window.setTimeout(() => {
      setToast((cur) => (cur === msg ? null : cur));
    }, 4200);
  }, []);

  const checkAuth = useCallback(async () => {
    setAuthState('checking');
    setAuthMsg(null);
    try {
      const me = await api.whoami(true);
      setWhoami(me);
      setAuthState('ready');
      if (isLoginPath(window.location.pathname) || inviteCodeFromPath(window.location.pathname)) {
        const dest = me.role === 'member' ? `${BASE_PATH}/jobs` : `${BASE_PATH}/`;
        window.history.replaceState({ tab: me.role === 'member' ? 'jobs' : 'watch' }, '', dest);
        setTab(me.role === 'member' ? 'jobs' : 'watch');
      }
    } catch (err) {
      if (err instanceof ApiError && (err.authRequired || err.status === 401 || err.status === 403)) {
        setAuthState('needs_token');
      } else {
        setAuthMsg(err instanceof Error ? err.message : 'Unable to reach pc-api');
        setAuthState('needs_token');
      }
    }
  }, []);

  useEffect(() => {
    if (!inviteCode && !isLoginPath(window.location.pathname)) {
      void checkAuth();
    }
    return subscribeAuthRequired(() => {
      setAuthMsg('Session expired — please sign in.');
      setAuthState('needs_token');
    });
  }, [checkAuth, inviteCode]);

  const isAdmin = whoami?.role !== 'member' && (whoami?.capabilities?.admin ?? true);
  const canSpace = Boolean(whoami?.capabilities?.space ?? isAdmin);
  const navItems = NAV_ITEMS.filter((item) => item.id !== 'space' || canSpace);

  // Ensure a member cannot stay on the Space tab (e.g. via deep link)
  useEffect(() => {
    if (authState === 'ready' && !canSpace && tab === 'space') {
      setTab('watch');
      window.history.replaceState({ tab: 'watch' }, '', `${BASE_PATH}/`);
    }
  }, [authState, canSpace, tab]);

  // Sync URL with tab state
  const navigateTab = useCallback((next: AppTab) => {
    if (next === 'space' && !canSpace) return;
    const { pathname, search } = window.location;
    if (next !== 'jobs' && isJobsPath(pathname)) {
      lastJobsUrl = jobsUrlForProfile(pathname, search, profileFromLocation(pathname, search));
    }
    setTab(next);
    const targetPath = pathForTab(next);
    const current = next === 'jobs' ? `${pathname}${search}` : pathname;
    if (current !== targetPath) {
      window.history.pushState({ tab: next }, '', targetPath);
    }
    window.scrollTo({ top: 0, behavior: 'instant' as ScrollBehavior });
  }, [canSpace]);

  useEffect(() => {
    const onPop = () => {
      const code = inviteCodeFromPath(window.location.pathname);
      setInviteCode(code);
      if (code || isLoginPath(window.location.pathname)) {
        setAuthState('needs_token');
        return;
      }
      setTab(tabFromPath(window.location.pathname));
    };
    window.addEventListener('popstate', onPop);
    return () => window.removeEventListener('popstate', onPop);
  }, []);

  const handleSignOut = useCallback(async () => {
    try {
      await api.logout();
    } catch {
      // Clear local credentials even if server logout fails
    }
    setStoredToken('');
    setWhoami(null);
    setInviteCode(null);
    setAuthMsg(null);
    setAuthState('needs_token');
  }, []);

  const isReady = authState === 'ready';
  const projector = useProjector(isReady, tab === 'remote');
  const space = useSpace(isReady && canSpace);

  if (authState === 'checking') {
    return (
      <div className="auth-screen">
        <div className="row text-dim">
          <span className="spinner" />
          <span>Connecting to PC Control…</span>
        </div>
      </div>
    );
  }

  if (authState === 'needs_token') {
    return (
      <AuthGate
        initialMessage={authMsg}
        inviteCode={inviteCode}
        onClearInvite={() => {
          setInviteCode(null);
          if (inviteCodeFromPath(window.location.pathname)) {
            window.history.replaceState({}, '', `${BASE_PATH}/`);
          }
        }}
        onAuthenticated={() => {
          setInviteCode(null);
          void checkAuth();
        }}
      />
    );
  }

  const showMiniBar =
    tab !== 'remote' &&
    Boolean(projector.session?.connected && projector.session.isPlaying && projector.session.nowPlaying);

  const activeToast = toast || space.toast;
  const hasStoredToken = Boolean(getStoredToken());
  const isUserSession = whoami?.auth === 'user_session';
  const accountLabel = whoami?.display_name || whoami?.name || whoami?.login || 'Connected';
  const accountRoleLabel = whoami?.role === 'member' ? 'Member' : isAdmin ? 'Admin' : '';

  return (
    <div className="app-shell">
      {/* Desktop / Tablet Sidebar */}
      <aside className="sidebar" aria-label="Primary navigation">
        <div className="sidebar-brand">
          <div className="status-line">
            <span className={`dot ${projector.isProjectorOn ? 'dot-ok' : 'dot-faint'}`} />
            <span className="truncate">{projector.projectorName}</span>
          </div>
          <div className="sidebar-brand-title">{tab === 'jobs' ? 'Jobs' : 'Watch'}</div>
        </div>

        <nav className="sidebar-nav">
          {navItems.map((item) => {
            const Icon = item.icon;
            const active = tab === item.id;
            return (
              <button
                key={item.id}
                type="button"
                className={`sidebar-item ${active ? 'active' : ''}`}
                onClick={() => navigateTab(item.id)}
              >
                <Icon size={19} />
                <span>{item.label}</span>
                {item.id === 'remote' && projector.session?.isPlaying && (
                  <span className="dot dot-ok" style={{ marginLeft: 'auto' }} />
                )}
              </button>
            );
          })}
        </nav>

        <div className="sidebar-footer">
          <div className="fs-12 text-faint truncate" style={{ padding: '0 8px' }}>
            {accountLabel}
            {accountRoleLabel ? ` · ${accountRoleLabel}` : ''}
          </div>
          {isUserSession || hasStoredToken ? (
            <button
              type="button"
              className="sidebar-item"
              style={{ height: 36, fontSize: 13 }}
              onClick={() => void handleSignOut()}
            >
              <LogOut size={16} />
              <span>Sign out</span>
            </button>
          ) : (
            <button
              type="button"
              className="sidebar-item"
              style={{ height: 36, fontSize: 13 }}
              onClick={() => setAuthState('needs_token')}
            >
              <KeyRound size={16} />
              <span>Sign in / Token</span>
            </button>
          )}
        </div>
      </aside>

      {/* Main Content */}
      <main
        className={`main-area ${showMiniBar ? 'has-mini-bar' : ''} ${tab === 'jobs' ? 'main-area-jobs' : ''} ${
          tab === 'watch' || tab === 'discover' ? 'main-area-fluid' : ''
        } ${tab === 'watch' ? 'main-area-watch' : ''}`}
      >
        {isUserSession && (
          <div className="mobile-account-bar">
            <span className="row" style={{ gap: 6 }}>
              <span className="dot dot-ok" />
              <span className="fs-12 text-dim">
                {accountLabel}
                {accountRoleLabel ? ` · ${accountRoleLabel}` : ''}
              </span>
            </span>
            <button
              type="button"
              className="btn btn-ghost btn-sm"
              style={{ height: 28, padding: '0 8px', fontSize: 12, color: 'var(--text-dim)' }}
              onClick={() => void handleSignOut()}
            >
              <LogOut size={13} />
              <span>Sign out</span>
            </button>
          </div>
        )}
        {tab === 'watch' && (
          <WatchPage
            projector={projector}
            space={space}
            onOpenDetail={setDetailTarget}
            onPlayHere={setPlayerTarget}
            onNotify={notify}
          />
        )}
        {tab === 'remote' && (
          <RemotePage
            projector={projector}
            onOpenDetail={setDetailTarget}
            onNotify={notify}
          />
        )}
        {tab === 'discover' && (
          <DiscoverPage
            onOpenDetail={setDetailTarget}
            onNotify={notify}
          />
        )}
        {tab === 'space' && canSpace && (
          <SpacePage
            space={space}
            onOpenDetail={setDetailTarget}
          />
        )}
        {tab === 'jobs' && (
          <Suspense
            fallback={
              <div className="row text-dim" style={{ padding: 24 }}>
                <span className="spinner" />
                <span>Loading Jobs…</span>
              </div>
            }
          >
            <JobsPage onNotify={notify} whoami={whoami} />
          </Suspense>
        )}
      </main>

      {/* Persistent Projector Mini-Player Bar */}
      {showMiniBar && (
        <MiniPlayerBar
          projector={projector}
          onOpenRemote={() => navigateTab('remote')}
        />
      )}

      {/* Mobile Bottom Navigation */}
      <nav className="bottom-nav" aria-label="Bottom navigation">
        {navItems.map((item) => {
          const Icon = item.icon;
          const active = tab === item.id;
          return (
            <button
              key={item.id}
              type="button"
              className={`bottom-nav-item ${active ? 'active' : ''}`}
              onClick={() => navigateTab(item.id)}
            >
              <span className="bottom-nav-pill">
                <Icon size={20} />
              </span>
              <span>{item.label}</span>
            </button>
          );
        })}
      </nav>

      {/* Item Detail Modal */}
      {detailTarget && (
        <ItemDetailModal
          target={detailTarget}
          projector={projector}
          space={space}
          canSpace={canSpace}
          latestStopSnapshot={latestStopSnapshot}
          onClose={() => {
            setDetailTarget(null);
            setLatestStopSnapshot(null);
          }}
          onNavigateItem={(next) => {
            setLatestStopSnapshot(null);
            setDetailTarget(next);
          }}
          onPlayHere={(pt) => {
            returnDetailRef.current = detailTarget;
            setDetailTarget(null);
            setPlayerTarget(pt);
          }}
          onNotify={notify}
        />
      )}

      {/* Full-Screen Built-In Web Video Player (lazy-loaded with hls.js) */}
      {playerTarget && (
        <Suspense
          fallback={
            <div className="player-overlay" style={{ alignItems: 'center', justifyContent: 'center' }}>
              <div className="row text-dim">
                <span className="spinner" />
                <span>Loading player…</span>
              </div>
            </div>
          }
        >
          <WebVideoPlayer
            target={playerTarget}
            projectorName={projector.projectorName}
            onClose={(stopSnapshot) => {
              setPlayerTarget(null);
              if (stopSnapshot) {
                setLatestStopSnapshot(stopSnapshot);
              }
              const returnDetail = returnDetailRef.current;
              returnDetailRef.current = null;
              if (returnDetail) {
                setDetailTarget(returnDetail);
              }
            }}
            onPlayNext={(next) => setPlayerTarget(next)}
            onHandoffToProjector={async (req) => {
              await projector.playOnProjector({
                jellyfinItemId: req.jellyfinItemId,
                mediaType: req.mediaType,
                title: req.title,
                startPositionTicks: req.startPositionTicks,
                syncPlayGroupId: req.syncPlayGroupId,
              });
              notify(`Handed off ${req.title} to ${projector.projectorName}`);
            }}
          />
        </Suspense>
      )}

      {/* Toast Notification */}
      {activeToast && (
        <div className="toast" role="status" aria-live="polite">
          <span className="dot dot-ok" />
          <span className="grow">{activeToast}</span>
          <button
            type="button"
            className="btn-ghost"
            style={{ width: 24, height: 24, display: 'flex', alignItems: 'center', justifyContent: 'center' }}
            onClick={() => {
              setToast(null);
              space.clearToast();
            }}
            aria-label="Dismiss notification"
          >
            <X size={14} />
          </button>
        </div>
      )}
    </div>
  );
};

export default App;
