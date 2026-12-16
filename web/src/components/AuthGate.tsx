import React, { useEffect, useState } from 'react';
import { KeyRound, Lock, ShieldAlert, User } from 'lucide-react';
import { api, getStoredToken, setStoredToken } from '../lib/api';
import type { InviteInfoResponse } from '../types/api';

interface AuthGateProps {
  onAuthenticated: () => void;
  initialMessage?: string | null;
  inviteCode?: string | null;
  onClearInvite?: () => void;
}

export const AuthGate: React.FC<AuthGateProps> = ({
  onAuthenticated,
  initialMessage,
  inviteCode,
  onClearInvite,
}) => {
  const [mode, setMode] = useState<'login' | 'token' | 'invite'>(inviteCode ? 'invite' : 'login');

  // Username + password state
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');

  // Invite redemption state
  const [inviteInfo, setInviteInfo] = useState<InviteInfoResponse | null>(null);
  const [inviteLoading, setInviteLoading] = useState(Boolean(inviteCode));
  const [invitePassword, setInvitePassword] = useState('');
  const [inviteConfirm, setInviteConfirm] = useState('');

  // Admin API Bearer token fallback state
  const [token, setToken] = useState(getStoredToken());

  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(initialMessage || null);

  useEffect(() => {
    if (!inviteCode) {
      if (mode === 'invite') setMode('login');
      return;
    }
    let cancelled = false;
    setMode('invite');
    setInviteLoading(true);
    setError(null);
    api
      .getInviteInfo(inviteCode)
      .then((info) => {
        if (cancelled) return;
        setInviteInfo(info);
        if (!info.valid) {
          const reasonMap: Record<string, string> = {
            expired: 'This invite link has expired. Ask Ayush for a new invite.',
            used: 'This invite link has already been used. Sign in with your password instead.',
            revoked: 'This invite link was revoked. Ask Ayush for a new invite.',
            disabled: 'This account is currently disabled.',
          };
          setError(reasonMap[info.reason || ''] || info.error || 'This invite link is invalid.');
        }
      })
      .catch((err) => {
        if (!cancelled) {
          setError(err instanceof Error ? err.message : 'Unable to verify invite link');
        }
      })
      .finally(() => {
        if (!cancelled) setInviteLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [inviteCode]);

  const submitLogin = async (e: React.FormEvent) => {
    e.preventDefault();
    const u = username.trim();
    if (!u || !password) {
      setError('Enter your username and password.');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      setStoredToken('');
      await api.login(u, password, 'Web Browser');
      onAuthenticated();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Sign in failed');
    } finally {
      setBusy(false);
    }
  };

  const submitInvite = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!inviteCode) return;
    if (invitePassword.length < 8) {
      setError('Password must be at least 8 characters.');
      return;
    }
    if (invitePassword !== inviteConfirm) {
      setError('Passwords do not match.');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      setStoredToken('');
      await api.redeemInvite(inviteCode, invitePassword, 'Web Browser');
      onClearInvite?.();
      onAuthenticated();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not activate account');
    } finally {
      setBusy(false);
    }
  };

  const submitToken = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = token.trim();
    if (!trimmed) {
      setError('Enter your PC Control API token.');
      return;
    }
    setBusy(true);
    setError(null);
    setStoredToken(trimmed);
    try {
      await api.whoami(true);
      onAuthenticated();
    } catch (err) {
      setStoredToken('');
      setError(err instanceof Error ? err.message : 'Token rejected by pc-api');
    } finally {
      setBusy(false);
    }
  };

  if (mode === 'invite' && inviteCode) {
    const displayName = inviteInfo?.display_name || inviteInfo?.username || 'there';
    const isValid = Boolean(inviteInfo?.valid);

    return (
      <div className="auth-screen">
        <form className="auth-card" onSubmit={submitInvite}>
          <div>
            <div className="status-line">
              <span className={`dot ${inviteLoading ? 'dot-faint' : isValid ? 'dot-ok' : 'dot-bad'}`} />
              <span>{inviteLoading ? 'Checking invite…' : isValid ? 'Invite verified' : 'Invite unavailable'}</span>
            </div>
            <h1 className="page-title" style={{ fontSize: 24, marginTop: 6 }}>
              {isValid ? `Welcome, ${displayName}` : 'PC Control Invite'}
            </h1>
            <p className="text-dim fs-13 mt-8" style={{ marginBottom: 0 }}>
              {isValid
                ? 'Choose a password to activate your account and sign in.'
                : 'Request a fresh invite link or sign in with an existing password.'}
            </p>
          </div>

          {error && (
            <div className="banner banner-bad" style={{ marginBottom: 0 }}>
              <span className="row">
                <ShieldAlert size={16} />
                <span>{error}</span>
              </span>
            </div>
          )}

          {inviteLoading ? (
            <div className="row text-dim" style={{ padding: '12px 0' }}>
              <span className="spinner" />
              <span>Verifying invite link…</span>
            </div>
          ) : isValid ? (
            <>
              <div className="col" style={{ gap: 6 }}>
                <label htmlFor="invite-password" className="section-label">
                  New password
                </label>
                <div className="input-wrap">
                  <Lock size={16} className="input-icon" />
                  <input
                    id="invite-password"
                    type="password"
                    className="input input-with-icon"
                    placeholder="At least 8 characters"
                    autoComplete="new-password"
                    value={invitePassword}
                    onChange={(e) => setInvitePassword(e.target.value)}
                    disabled={busy}
                    autoFocus
                  />
                </div>
              </div>

              <div className="col" style={{ gap: 6 }}>
                <label htmlFor="invite-confirm" className="section-label">
                  Confirm password
                </label>
                <div className="input-wrap">
                  <Lock size={16} className="input-icon" />
                  <input
                    id="invite-confirm"
                    type="password"
                    className="input input-with-icon"
                    placeholder="Re-enter password"
                    autoComplete="new-password"
                    value={inviteConfirm}
                    onChange={(e) => setInviteConfirm(e.target.value)}
                    disabled={busy}
                  />
                </div>
              </div>

              <button
                type="submit"
                className="btn btn-primary"
                disabled={busy || invitePassword.length < 8 || invitePassword !== inviteConfirm}
              >
                {busy ? <span className="spinner" style={{ borderTopColor: '#000' }} /> : null}
                <span>{busy ? 'Activating…' : 'Set password & sign in'}</span>
              </button>
            </>
          ) : (
            <button
              type="button"
              className="btn btn-subtle"
              onClick={() => {
                setError(null);
                onClearInvite?.();
                setMode('login');
              }}
            >
              Go to sign in
            </button>
          )}
        </form>
      </div>
    );
  }

  return (
    <div className="auth-screen">
      <form className="auth-card" onSubmit={mode === 'login' ? submitLogin : submitToken}>
        <div>
          <div className="status-line">
            <span className="dot dot-ok" />
            <span>PC Control</span>
          </div>
          <h1 className="page-title" style={{ fontSize: 24, marginTop: 6 }}>
            {mode === 'login' ? 'Sign in' : 'API token'}
          </h1>
          <p className="text-dim fs-13 mt-8" style={{ marginBottom: 0 }}>
            {mode === 'login'
              ? 'Sign in with your account to access Jobs, Watch, and Projector Remote.'
              : 'Paste your admin Bearer token from ~/.config/pc-control/api-token.'}
          </p>
        </div>

        {error && (
          <div className="banner banner-bad" style={{ marginBottom: 0 }}>
            <span className="row">
              <ShieldAlert size={16} />
              <span>{error}</span>
            </span>
          </div>
        )}

        {mode === 'login' ? (
          <>
            <div className="col" style={{ gap: 6 }}>
              <label htmlFor="pcc-username" className="section-label">
                Username
              </label>
              <div className="input-wrap">
                <User size={16} className="input-icon" />
                <input
                  id="pcc-username"
                  type="text"
                  className="input input-with-icon"
                  placeholder="amrita"
                  autoComplete="username"
                  autoCapitalize="none"
                  spellCheck={false}
                  value={username}
                  onChange={(e) => setUsername(e.target.value)}
                  disabled={busy}
                  autoFocus
                />
              </div>
            </div>

            <div className="col" style={{ gap: 6 }}>
              <label htmlFor="pcc-password" className="section-label">
                Password
              </label>
              <div className="input-wrap">
                <Lock size={16} className="input-icon" />
                <input
                  id="pcc-password"
                  type="password"
                  className="input input-with-icon"
                  placeholder="Enter password"
                  autoComplete="current-password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  disabled={busy}
                />
              </div>
            </div>

            <button
              type="submit"
              className="btn btn-primary"
              disabled={busy || !username.trim() || !password}
            >
              {busy ? <span className="spinner" style={{ borderTopColor: '#000' }} /> : null}
              <span>{busy ? 'Signing in…' : 'Sign in'}</span>
            </button>

            <button
              type="button"
              className="btn btn-ghost btn-sm"
              style={{ color: 'var(--text-faint)', marginTop: -4 }}
              onClick={() => {
                setError(null);
                setMode('token');
              }}
              disabled={busy}
            >
              <KeyRound size={14} />
              <span>Use admin API token</span>
            </button>
          </>
        ) : (
          <>
            <div className="col" style={{ gap: 6 }}>
              <label htmlFor="pc-api-token" className="section-label">
                API Bearer token
              </label>
              <div className="input-wrap">
                <KeyRound size={16} className="input-icon" />
                <input
                  id="pc-api-token"
                  type="password"
                  className="input input-with-icon mono"
                  placeholder="Paste token from ~/.config/pc-control/api-token"
                  autoComplete="current-password"
                  value={token}
                  onChange={(e) => setToken(e.target.value)}
                  disabled={busy}
                  autoFocus
                />
              </div>
            </div>

            <button type="submit" className="btn btn-primary" disabled={busy || !token.trim()}>
              {busy ? <span className="spinner" style={{ borderTopColor: '#000' }} /> : null}
              <span>{busy ? 'Verifying…' : 'Connect'}</span>
            </button>

            <button
              type="button"
              className="btn btn-ghost btn-sm"
              style={{ color: 'var(--text-faint)', marginTop: -4 }}
              onClick={() => {
                setError(null);
                setMode('login');
              }}
              disabled={busy}
            >
              <span>Back to username & password</span>
            </button>
          </>
        )}
      </form>
    </div>
  );
};
