import { useState } from 'react';
import { GitBranch, ShieldCheck, Sparkles } from 'lucide-react';
import { startGitHubConnect } from '../api.js';

export default function LoginPage({ status, initialError }) {
  const [connecting, setConnecting] = useState(false);
  const [error, setError] = useState(initialError || '');

  const handleConnect = async () => {
    setConnecting(true);
    setError('');
    try {
      const { authorizeUrl } = await startGitHubConnect();
      if (authorizeUrl) {
        window.location.assign(authorizeUrl);
      } else {
        setError('Server did not return a GitHub authorization URL.');
        setConnecting(false);
      }
    } catch (err) {
      setError(err.message || 'Failed to start GitHub connection.');
      setConnecting(false);
    }
  };

  return (
    <div className="login-shell">
      <div className="login-card">
        <div className="login-brand">
          <Sparkles size={28} className="brand-icon" />
          <h1>CodePilot</h1>
        </div>
        <p className="login-subtitle">
          Connect your GitHub account to access your workspaces, clone repositories, and open
          automated Pull Requests after tests pass.
        </p>

        {error && <div className="inline-error">{error}</div>}

        {status && !status.appConfigured ? (
          <div className="gh-note login-warning">
            GitHub App is not configured on the server yet. Set{' '}
            <code>codepilot.github.app-id</code>, <code>codepilot.github.app-slug</code>, and{' '}
            <code>codepilot.github.private-key-path</code> in{' '}
            <code>application-local.properties</code> and restart the backend.
          </div>
        ) : (
          <button
            type="button"
            className="btn-primary login-btn"
            onClick={handleConnect}
            disabled={connecting}
          >
            <GitBranch size={16} />
            {connecting ? 'Redirecting to GitHub...' : 'Connect with GitHub'}
          </button>
        )}

        <div className="login-trust">
          <ShieldCheck size={14} />
          <span>Uses GitHub App short-lived tokens — never stores passwords or PATs.</span>
        </div>
      </div>
    </div>
  );
}
