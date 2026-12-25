import { useCallback, useEffect, useState } from 'react';
import { disconnectGitHub, getGitHubStatus } from './api.js';
import LoginPage from './pages/LoginPage.jsx';
import WorkspacesPage from './pages/WorkspacesPage.jsx';
import IdePage from './pages/IdePage.jsx';

function parseWorkspaceFromHash() {
  const hash = window.location.hash || '#/';
  const match = hash.match(/^#\/workspace\/([^/?#]+)/);
  return match ? decodeURIComponent(match[1]) : null;
}

export default function App() {
  const [activeWorkspace, setActiveWorkspace] = useState(parseWorkspaceFromHash);
  const [authStatus, setAuthStatus] = useState(null);
  const [authLoading, setAuthLoading] = useState(true);
  const [authMessage, setAuthMessage] = useState('');
  const [authError, setAuthError] = useState('');

  const refreshAuth = useCallback(async () => {
    setAuthLoading(true);
    try {
      const status = await getGitHubStatus();
      setAuthStatus(status);
      return status;
    } catch (err) {
      setAuthError(err.message || 'Failed to check GitHub connection.');
      setAuthStatus(null);
      return null;
    } finally {
      setAuthLoading(false);
    }
  }, []);

  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    // If GitHub's Redirect URI points to the frontend (e.g. http://localhost:5173/),
    // forward the OAuth/App callback params to the backend handler seamlessly.
    if ((params.has('code') || params.has('installation_id')) && params.has('state')) {
      window.location.replace(`/api/v1/github/callback${window.location.search}`);
      return;
    }
    const ghParam = params.get('github');
    if (ghParam === 'connected') {
      const account = params.get('account');
      setAuthMessage(account ? `Connected as @${account}.` : 'Connected to GitHub.');
      window.history.replaceState({}, '', window.location.pathname + window.location.hash);
    } else if (ghParam === 'error') {
      setAuthError(params.get('message') || 'GitHub authorization failed.');
      window.history.replaceState({}, '', window.location.pathname + window.location.hash);
    }
    refreshAuth();
  }, [refreshAuth]);

  useEffect(() => {
    const onHashChange = () => setActiveWorkspace(parseWorkspaceFromHash());
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, []);

  const openWorkspace = (workspaceId) => {
    window.location.hash = `#/workspace/${encodeURIComponent(workspaceId)}`;
  };

  const goHome = () => {
    window.location.hash = '#/';
  };

  const handleSignOut = async () => {
    try {
      await disconnectGitHub();
    } catch {
      // Clear local UI state even if disconnect failed.
    }
    setAuthMessage('');
    setAuthError('');
    window.location.hash = '#/';
    await refreshAuth();
  };

  if (authLoading) {
    return (
      <div className="login-shell">
        <div className="empty-state">Checking GitHub session...</div>
      </div>
    );
  }

  if (!authStatus?.connected) {
    return <LoginPage status={authStatus} initialError={authError} onConnected={refreshAuth} />;
  }

  if (activeWorkspace) {
    return <IdePage workspaceId={activeWorkspace} onBack={goHome} />;
  }

  return (
    <WorkspacesPage
      authStatus={authStatus}
      bannerMessage={authMessage}
      onDismissBanner={() => setAuthMessage('')}
      onSelectWorkspace={openWorkspace}
      onSignOut={handleSignOut}
    />
  );
}
