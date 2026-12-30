import React, { Suspense, lazy, useCallback, useEffect, useRef, useState } from 'react';
import {
  BookHeart,
  Briefcase,
  Compass,
  HardDrive,
  KeyRound,
  LogOut,
  MessageSquare,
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
import { usePageActivity } from './hooks/usePageActivity';
import { useProjector } from './hooks/useProjector';
import { useSpace } from './hooks/useSpace';
import { clearAuthImageCache } from './components/AuthImage';
import { AuthGate } from './components/AuthGate';
import { MiniPlayerBar } from './components/MiniPlayerBar';
import type { DetailTarget } from './components/ItemDetailModal';
import type { WebPlaybackStopSnapshot, WebPlayerTarget } from './components/WebVideoPlayer';
import { isJobsPath, jobsUrlForProfile, profileFromLocation } from './lib/jobsRoute';
import { isPlacesPath, placesBasePath } from './lib/placesRoute';
import type { WhoAmIResponse } from './types/api';

const WatchPage = lazy(() => import('./pages/WatchPage').then((m) => ({ default: m.WatchPage })));
const RemotePage = lazy(() => import('./pages/RemotePage').then((m) => ({ default: m.RemotePage })));
const DiscoverPage = lazy(() => import('./pages/DiscoverPage').then((m) => ({ default: m.DiscoverPage })));
const SpacePage = lazy(() => import('./pages/SpacePage').then((m) => ({ default: m.SpacePage })));
const ItemDetailModal = lazy(() => import('./components/ItemDetailModal').then((m) => ({ default: m.ItemDetailModal })));
const ChatPage = lazy(() => import('./pages/ChatPage'));
const JobsPage = lazy(() => import('./pages/JobsPage'));
const PlacesPage = lazy(() => import('./pages/PlacesPage'));

const WebVideoPlayer = lazy(() =>
  import('./components/WebVideoPlayer').then((m) => ({ default: m.WebVideoPlayer })),
);

class LoadBoundary extends React.Component<React.PropsWithChildren<{ onDismiss?: () => void }>, { failed: boolean }> {
  state = { failed: false };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  render() {
    if (!this.state.failed) return this.props.children;
    return (
      <div className={this.props.onDismiss ? 'toast' : 'banner banner-warn'} role="alert">
        This view could not load. Check your connection and reload the page.
        <button type="button" className="btn btn-subtle btn-sm" onClick={() => window.location.reload()}>
          Reload
        </button>
        {this.props.onDismiss && (
          <button type="button" className="btn btn-subtle btn-sm" onClick={this.props.onDismiss}>Close</button>
        )}
      </div>
    );
  }
}

type AppTab = 'watch' | 'remote' | 'discover' | 'space' | 'jobs' | 'places' | 'chat';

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
  // /places, /pc/places, /pc/watch/places, plus /places/{id} detail deep links.
  if (isPlacesPath(pathname)) return 'places';
  const clean = pathname.replace(/\/+$/, '');
  if (clean === '/pc/watch/chat') return 'chat';
  if (clean.endsWith('/remote')) return 'remote';
  if (clean.endsWith('/discover')) return 'discover';
  if (clean.endsWith('/space')) return 'space';
  // /jobs, /pc/jobs, /pc/watch/jobs, plus /jobs/{profile} variants (e.g. /jobs/amrita).
  if (isJobsPath(clean)) return 'jobs';
  return 'watch';
}

// Last jobs URL (path + ?query) seen before leaving the Jobs tab, so coming back keeps the profile.
let lastJobsUrl: string | null = null;
let lastPlacesBase: string | null = null;

function pathForTab(tab: AppTab): string {
  if (tab === 'jobs') {
    // Keep the short /jobs (Cloudflare root) or /pc/jobs (tailnet) URL the user arrived on,
    // including a profile suffix such as /jobs/amrita.
    const { pathname, search } = window.location;
    if (isJobsPath(pathname)) return jobsUrlForProfile(pathname, search, profileFromLocation(pathname, search));
    if (lastJobsUrl) return lastJobsUrl;
    return `${BASE_PATH}/jobs`;
  }
  if (tab === 'places') {
    // Keep the short /places (Cloudflare root) or /pc/places (tailnet) base the user arrived on.
    const { pathname } = window.location;
    if (isPlacesPath(pathname)) return placesBasePath(pathname);
    return lastPlacesBase || `${BASE_PATH}/places`;
  }
  return tab === 'watch' ? `${BASE_PATH}/` : `${BASE_PATH}/${tab}`;
}

const NAV_ITEMS: { id: AppTab; label: string; icon: LucideIcon }[] = [
  { id: 'watch', label: 'Watch', icon: Play },
  { id: 'remote', label: 'Remote', icon: Tv },
  { id: 'discover', label: 'Discover', icon: Compass },
  { id: 'space', label: 'Space', icon: HardDrive },
  { id: 'jobs', label: 'Jobs', icon: Briefcase },
  { id: 'chat', label: 'Chat', icon: MessageSquare },
  { id: 'places', label: 'Scrapbook', icon: BookHeart },
];

export const App: React.FC = () => {
  const [inviteCode, setInviteCode] = useState<string | null>(() =>
    inviteCodeFromPath(window.location.pathname),
  );
  const [authState, setAuthState] = useState<'checking' | 'ready' | 'needs_token' | 'unreachable'>(() =>
    inviteCodeFromPath(window.location.pathname) || isLoginPath(window.location.pathname)
      ? 'needs_token'
      : 'checking',
  );
  const [authMsg, setAuthMsg] = useState<string | null>(null);
  const [whoami, setWhoami] = useState<WhoAmIResponse | null>(null);

  const [tab, setTab] = useState<AppTab>(() => tabFromPath(window.location.pathname));
  const authRequest = useRef<AbortController | null>(null);
  const checkAuth = useCallback(async () => {
    authRequest.current?.abort();
    const request = new AbortController();
    authRequest.current = request;
    setAuthState('checking');
    setAuthMsg(null);
    try {
      const me = await api.whoami(true, request.signal);
      if (request.signal.aborted) return;
      setWhoami(me);
      setAuthState('ready');
      if (isLoginPath(window.location.pathname) || inviteCodeFromPath(window.location.pathname)) {
        const dest = me.role === 'member' ? `${BASE_PATH}/jobs` : `${BASE_PATH}/`;
        window.history.replaceState({ tab: me.role === 'member' ? 'jobs' : 'watch' }, '', dest);
        setTab(me.role === 'member' ? 'jobs' : 'watch');
      }
    } catch (err) {
      if (request.signal.aborted) return;
      if (err instanceof ApiError && (err.authRequired || err.status === 401 || err.status === 403)) {
        setAuthState('needs_token');
      } else {
        setAuthMsg(err instanceof Error ? err.message : 'Unable to reach PC Control');
        setAuthState('unreachable');
      }
    }
  }, []);

  useEffect(() => {
    if (!inviteCode && !isLoginPath(window.location.pathname)) {
      void checkAuth();
    }
    const unsubscribe = subscribeAuthRequired(() => {
      authRequest.current?.abort();
      setAuthMsg('Session expired — please sign in.');
      setAuthState('needs_token');
    });
    return () => {
      unsubscribe();
      authRequest.current?.abort();
    };
  }, [checkAuth, inviteCode]);

  useEffect(() => {
    if (authState !== 'unreachable') return;
    const retry = () => void checkAuth();
    window.addEventListener('online', retry);
    return () => window.removeEventListener('online', retry);
  }, [authState, checkAuth]);

  const isAdmin = whoami?.role !== 'member' && (whoami?.capabilities?.admin ?? true);
  const canSpace = Boolean(whoami?.capabilities?.space ?? isAdmin);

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
    if (next !== 'places' && isPlacesPath(pathname)) lastPlacesBase = placesBasePath(pathname);
    setTab(next);
    const targetPath = pathForTab(next);
    const current = next === 'jobs' ? `${pathname}${search}` : next === 'places' && isPlacesPath(pathname) ? placesBasePath(pathname) : pathname;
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

  if (authState === 'unreachable') {
    return (
      <div className="auth-screen">
        <section className="card card-pad col" role="alert">
          <h1 className="page-title">Can’t reach PC Control</h1>
          <p className="text-dim">{authMsg}</p>
          <button type="button" className="btn btn-primary" onClick={() => void checkAuth()}>Retry</button>
          <button type="button" className="btn btn-subtle" onClick={() => setAuthState('needs_token')}>
            Sign in with another account
          </button>
        </section>
      </div>
    );
  }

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
          // Clearing an invite triggers the auth effect, except on the explicit login route.
          setInviteCode(null);
          if (!inviteCode || isLoginPath(window.location.pathname)) void checkAuth();
        }}
      />
    );
  }

  return (
    <Dashboard
      tab={tab}
      whoami={whoami}
      isAdmin={isAdmin}
      canSpace={canSpace}
      navigateTab={navigateTab}
      handleSignOut={handleSignOut}
      onSignIn={() => setAuthState('needs_token')}
    />
  );
};

// Unmount the live sessions, storage snapshots and playback targets together on sign-out.
function Dashboard({ tab, whoami, isAdmin, canSpace, navigateTab, handleSignOut, onSignIn }: {
  tab: AppTab;
  whoami: WhoAmIResponse | null;
  isAdmin: boolean;
  canSpace: boolean;
  navigateTab: (tab: AppTab) => void;
  handleSignOut: () => Promise<void>;
  onSignIn: () => void;
}) {
  useEffect(() => clearAuthImageCache, []);
  const canChat = whoami?.capabilities?.chat ?? isAdmin;
  const navItems = NAV_ITEMS.filter((item) =>
    (item.id !== 'space' || canSpace) && (item.id !== 'chat' || canChat),
  );
  const [detailTarget, setDetailTarget] = useState<DetailTarget | null>(null);
  const [playerTarget, setPlayerTarget] = useState<WebPlayerTarget | null>(null);
  const [latestStopSnapshot, setLatestStopSnapshot] = useState<WebPlaybackStopSnapshot | null>(null);
  const returnDetailRef = useRef<DetailTarget | null>(null);
  const [toast, setToast] = useState<string | null>(null);

  const notify = useCallback((msg: string) => {
    setToast(msg);
  }, []);

  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(null), 4200);
    return () => window.clearTimeout(timer);
  }, [toast]);

  const pageActive = usePageActivity();
  const projector = useProjector(pageActive, tab === 'remote');
  const needsSpace = tab === 'space' || tab === 'watch' || detailTarget !== null;
  const space = useSpace(canSpace && pageActive && needsSpace);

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
          <div className="sidebar-brand-title">{tab === 'chat' ? 'Chat' : tab === 'jobs' ? 'Jobs' : tab === 'places' ? 'Scrapbook' : 'Watch'}</div>
        </div>

        <nav className="sidebar-nav">
          {navItems.map((item) => {
            const Icon = item.icon;
            const active = tab === item.id;
            return (
              <button
                key={item.id}
                type="button"
                aria-current={active ? 'page' : undefined}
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
              onClick={onSignIn}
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
          tab === 'watch' || tab === 'discover' ? 'main-area-fluid' : tab === 'places' ? 'main-area-places' : ''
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
        {!pageActive && !document.hidden && (
          <div className="banner banner-warn" role="status">Offline. Live updates will resume when you reconnect.</div>
        )}
        <LoadBoundary key={tab}>
          <Suspense fallback={<div className="row text-dim" role="status"><span className="spinner" />Loading…</div>}>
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
            {tab === 'chat' && canChat && <ChatPage active={pageActive} onNotify={notify} />}
            {tab === 'jobs' && <JobsPage onNotify={notify} whoami={whoami} />}
            {tab === 'places' && <PlacesPage onNotify={notify} whoami={whoami} isAdmin={isAdmin} />}
          </Suspense>
        </LoadBoundary>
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
              aria-current={active ? 'page' : undefined}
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
        <LoadBoundary onDismiss={() => setDetailTarget(null)}>
          <Suspense fallback={<div className="toast" role="status">Loading details…</div>}>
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
          </Suspense>
        </LoadBoundary>
      )}

      {/* Full-Screen Built-In Web Video Player (lazy-loaded with hls.js) */}
      {playerTarget && (
        <LoadBoundary onDismiss={() => {
          setPlayerTarget(null);
          setDetailTarget(returnDetailRef.current);
          returnDetailRef.current = null;
        }}>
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
        </LoadBoundary>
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
}

export default App;
