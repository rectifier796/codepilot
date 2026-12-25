import { useEffect, useRef, useState } from 'react';
import { Check, Copy, ExternalLink, GitBranch, Loader2, ShieldCheck, Sparkles } from 'lucide-react';
import {
  pollGitHubDeviceLogin,
  startGitHubConnect,
  startGitHubDeviceLogin,
} from '../api.js';

export default function LoginPage({ status, initialError, onConnected }) {
  const [connecting, setConnecting] = useState(false);
  const [error, setError] = useState(initialError || '');
  const [device, setDevice] = useState(null);
  const [copied, setCopied] = useState(false);
  const timerRef = useRef(null);

  useEffect(() => () => {
    if (timerRef.current) {
      clearTimeout(timerRef.current);
    }
  }, []);

  const schedulePoll = (intervalSeconds) => {
    if (timerRef.current) {
      clearTimeout(timerRef.current);
    }
    timerRef.current = setTimeout(async () => {
      try {
        const res = await pollGitHubDeviceLogin();
        if (res.status === 'CONNECTED') {
          setDevice(null);
          setConnecting(false);
          onConnected?.();
          return;
        }
        if (res.status === 'PENDING' || res.status === 'SLOW_DOWN') {
          schedulePoll(Math.max(res.interval || intervalSeconds, 2));
          return;
        }
        setDevice(null);
        setConnecting(false);
        setError(res.message || 'GitHub sign-in failed.');
      } catch (err) {
        setDevice(null);
        setConnecting(false);
        setError(err.message || 'Failed to check GitHub approval status.');
      }
    }, Math.max(intervalSeconds, 2) * 1000);
  };

  const handleConnect = async () => {
    setConnecting(true);
    setError('');
    setCopied(false);

    if (status?.deviceFlowConfigured) {
      try {
        const started = await startGitHubDeviceLogin();
        setDevice(started);
        try {
          await navigator.clipboard.writeText(started.userCode);
          setCopied(true);
        } catch {
          // Clipboard access is optional.
        }
        schedulePoll(started.interval || 5);
      } catch (err) {
        setError(err.message || 'Failed to start GitHub sign-in.');
        setConnecting(false);
      }
      return;
    }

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

  const handleCopy = async () => {
    if (!device?.userCode) return;
    try {
      await navigator.clipboard.writeText(device.userCode);
      setCopied(true);
    } catch {
      setCopied(false);
    }
  };

  const handleCancel = () => {
    if (timerRef.current) {
      clearTimeout(timerRef.current);
    }
    setDevice(null);
    setConnecting(false);
  };

  const configured = status?.deviceFlowConfigured || status?.appConfigured;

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

        {status && !configured ? (
          <div className="gh-note login-warning">
            GitHub sign-in is not configured on the server yet. Set{' '}
            <code>codepilot.github.device-client-id</code> (public client ID with{' '}
            <strong>Enable Device Flow</strong> checked on GitHub) in{' '}
            <code>application-local.properties</code> and restart the backend.
          </div>
        ) : device ? (
          <div className="device-box">
            <p className="gh-note">
              Enter this one-time code on GitHub to finish signing in:
            </p>
            <div className="device-code-row">
              <span className="device-code">{device.userCode}</span>
              <button type="button" className="btn-secondary-sm" onClick={handleCopy}>
                {copied ? <Check size={13} /> : <Copy size={13} />}
                {copied ? 'Copied' : 'Copy'}
              </button>
            </div>
            <a
              href={device.verificationUri}
              target="_blank"
              rel="noreferrer"
              className="btn-primary login-btn"
              style={{ textDecoration: 'none' }}
            >
              Open GitHub to Authorize <ExternalLink size={14} />
            </a>
            <div className="device-waiting">
              <Loader2 size={13} className="spin" />
              <span>Waiting for approval on GitHub...</span>
            </div>
            <button type="button" className="btn-link" onClick={handleCancel}>
              Cancel
            </button>
          </div>
        ) : (
          <button
            type="button"
            className="btn-primary login-btn"
            onClick={handleConnect}
            disabled={connecting}
          >
            <GitBranch size={16} />
            {connecting ? 'Connecting...' : 'Connect with GitHub'}
          </button>
        )}

        <div className="login-trust">
          <ShieldCheck size={14} />
          <span>No PATs, client secrets, or private keys required — token lives in memory only.</span>
        </div>
      </div>
    </div>
  );
}
