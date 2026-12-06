import React, { useState } from 'react';
import { KeyRound, ShieldAlert } from 'lucide-react';
import { api, getStoredToken, setStoredToken } from '../lib/api';

interface AuthGateProps {
  onAuthenticated: () => void;
  initialMessage?: string | null;
}

export const AuthGate: React.FC<AuthGateProps> = ({ onAuthenticated, initialMessage }) => {
  const [token, setToken] = useState(getStoredToken());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(initialMessage || null);

  const submit = async (e: React.FormEvent) => {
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

  return (
    <div className="auth-screen">
      <form className="auth-card" onSubmit={submit}>
        <div>
          <div className="status-line">
            <span className="dot dot-warn" />
            <span>Authentication required</span>
          </div>
          <h1 className="page-title" style={{ fontSize: 24, marginTop: 6 }}>
            Watch · PC Control
          </h1>
          <p className="text-dim fs-13 mt-8" style={{ marginBottom: 0 }}>
            Connect via Tailscale for automatic access, or enter your API Bearer token to use this app over Cloudflare.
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
            />
          </div>
        </div>

        <button type="submit" className="btn btn-primary" disabled={busy || !token.trim()}>
          {busy ? <span className="spinner" style={{ borderTopColor: '#000' }} /> : null}
          <span>{busy ? 'Verifying…' : 'Connect'}</span>
        </button>
      </form>
    </div>
  );
};
