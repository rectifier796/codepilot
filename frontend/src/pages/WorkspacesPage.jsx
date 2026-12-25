import { useCallback, useEffect, useState } from 'react';
import {
  ArrowRight,
  ExternalLink,
  FolderGit2,
  FolderOpen,
  GitBranch,
  LogOut,
  Plus,
  RefreshCw,
  Sparkles,
} from 'lucide-react';
import {
  createUserWorkspace,
  listGitHubBranches,
  listGitHubRepositories,
  listUserWorkspaces,
} from '../api.js';

export default function WorkspacesPage({
  authStatus,
  bannerMessage,
  onDismissBanner,
  onSelectWorkspace,
  onSignOut,
}) {
  const [workspaces, setWorkspaces] = useState([]);
  const [repos, setRepos] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  const [name, setName] = useState('');
  const [selectedRepo, setSelectedRepo] = useState('');
  const [branches, setBranches] = useState([]);
  const [selectedBranch, setSelectedBranch] = useState('');
  const [branchesLoading, setBranchesLoading] = useState(false);
  const [creating, setCreating] = useState(false);
  const [createError, setCreateError] = useState('');

  const loadData = useCallback(async () => {
    setLoading(true);
    setError('');
    try {
      const [wsData, repoData] = await Promise.all([
        listUserWorkspaces(),
        listGitHubRepositories(),
      ]);
      setWorkspaces(Array.isArray(wsData) ? wsData : []);
      setRepos(Array.isArray(repoData) ? repoData : []);
    } catch (err) {
      setError(err.message || 'Failed to load workspaces or repositories.');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    loadData();
  }, [loadData]);

  const handleRepoChange = async (value) => {
    setSelectedRepo(value);
    setBranches([]);
    setSelectedBranch('');
    if (!value) {
      return;
    }
    const repoObj = repos.find((r) => r.fullName === value);
    if (!name.trim()) {
      const repoPart = value.split('/')[1] || value;
      setName(repoPart.replace(/[^A-Za-z0-9._-]/g, '-'));
    }
    const defaultBranch = repoObj?.defaultBranch || 'main';
    setSelectedBranch(defaultBranch);

    const [owner, repoName] = value.split('/');
    if (!owner || !repoName) {
      return;
    }
    setBranchesLoading(true);
    try {
      const branchList = await listGitHubBranches(owner, repoName);
      if (Array.isArray(branchList) && branchList.length > 0) {
        setBranches(branchList);
        setSelectedBranch(branchList.includes(defaultBranch) ? defaultBranch : branchList[0]);
      } else {
        setBranches([defaultBranch]);
      }
    } catch {
      setBranches([defaultBranch]);
    } finally {
      setBranchesLoading(false);
    }
  };

  const handleCreate = async (e) => {
    e.preventDefault();
    if (!name.trim()) {
      setCreateError('Workspace name is required.');
      return;
    }
    setCreating(true);
    setCreateError('');
    try {
      const created = await createUserWorkspace({
        workspaceName: name,
        repoFullName: selectedRepo || null,
        branch: selectedRepo ? selectedBranch || null : null,
      });
      setName('');
      setSelectedRepo('');
      setBranches([]);
      setSelectedBranch('');
      await loadData();
      if (created?.name) {
        onSelectWorkspace(created.name);
      }
    } catch (err) {
      setCreateError(err.message || 'Failed to create workspace.');
    } finally {
      setCreating(false);
    }
  };

  const manageReposUrl = !authStatus?.deviceFlowConfigured && authStatus?.appSlug
    ? `https://github.com/apps/${encodeURIComponent(authStatus.appSlug)}/installations/new`
    : null;

  return (
    <div className="home-shell">
      <header className="home-header space-between">
        <div className="brand">
          <Sparkles size={20} className="brand-icon" />
          <span>CodePilot</span>
          <span className="brand-tag">AI Software Delivery IDE</span>
        </div>

        <div className="header-account">
          <span className="account-pill">
            <GitBranch size={13} />
            @{authStatus?.githubLogin || 'github'}
          </span>
          <button type="button" className="btn-secondary-sm" onClick={onSignOut}>
            <LogOut size={13} />
            Disconnect
          </button>
        </div>
      </header>

      <main className="home-main">
        <section className="home-card">
          <div className="home-card-header">
            <Plus size={16} />
            <h2>Create Workspace</h2>
          </div>

          {bannerMessage && (
            <div className="inline-success flex-row space-between">
              <span>{bannerMessage}</span>
              <button type="button" className="icon-btn" onClick={onDismissBanner} title="Dismiss">
                ×
              </button>
            </div>
          )}

          <form onSubmit={handleCreate} className="create-form">
            <label className="field">
              <span>Workspace Name *</span>
              <input
                type="text"
                placeholder="e.g. my-spring-service"
                value={name}
                onChange={(e) => setName(e.target.value)}
                disabled={creating}
                autoFocus
              />
            </label>

            <label className="field">
              <div className="flex-row space-between">
                <span>GitHub Repository</span>
                {manageReposUrl && (
                  <a
                    href={manageReposUrl}
                    target="_blank"
                    rel="noreferrer"
                    className="repo-manage-link"
                  >
                    Manage repos <ExternalLink size={11} />
                  </a>
                )}
              </div>
              <select
                value={selectedRepo}
                onChange={(e) => handleRepoChange(e.target.value)}
                disabled={creating || loading}
              >
                <option value="">Blank workspace (no repository)</option>
                {repos.map((repo) => (
                  <option key={repo.fullName} value={repo.fullName}>
                    {repo.fullName}
                    {repo.isPrivate ? ' (private)' : ''}
                  </option>
                ))}
              </select>
            </label>

            {selectedRepo && (
              <label className="field">
                <span>Branch {branchesLoading ? '(loading...)' : ''}</span>
                {branches.length > 0 ? (
                  <select
                    value={selectedBranch}
                    onChange={(e) => setSelectedBranch(e.target.value)}
                    disabled={creating || branchesLoading}
                  >
                    {branches.map((branch) => (
                      <option key={branch} value={branch}>
                        {branch}
                      </option>
                    ))}
                  </select>
                ) : (
                  <input
                    type="text"
                    placeholder="e.g. main"
                    value={selectedBranch}
                    onChange={(e) => setSelectedBranch(e.target.value)}
                    disabled={creating || branchesLoading}
                  />
                )}
              </label>
            )}

            {repos.length === 0 && !loading && (
              <div className="gh-note">
                No repositories granted to this GitHub App yet. Use <strong>Manage repos</strong>{' '}
                above to select repositories on GitHub, then click refresh.
              </div>
            )}

            {createError && <div className="inline-error">{createError}</div>}

            <button type="submit" className="btn-primary" disabled={creating}>
              {creating ? 'Creating...' : 'Create & Open Workspace'}
            </button>
          </form>
        </section>

        <section className="home-card">
          <div className="home-card-header space-between">
            <div className="flex-row">
              <FolderOpen size={16} />
              <h2>Your Workspaces</h2>
              <span className="count-badge">{workspaces.length}</span>
            </div>
            <button
              type="button"
              className="icon-btn"
              onClick={loadData}
              title="Refresh workspaces and repositories"
              disabled={loading}
            >
              <RefreshCw size={14} className={loading ? 'spin' : ''} />
            </button>
          </div>

          {error && <div className="inline-error">{error}</div>}

          {loading ? (
            <div className="empty-state">Loading your workspaces...</div>
          ) : workspaces.length === 0 ? (
            <div className="empty-state">
              You have no workspaces yet. Enter a name and choose a repository on the left to
              create one.
            </div>
          ) : (
            <div className="workspace-list">
              {workspaces.map((ws) => (
                <button
                  key={ws.name}
                  type="button"
                  className="workspace-item"
                  onClick={() => onSelectWorkspace(ws.name)}
                >
                  <div className="workspace-item-main">
                    {ws.cloned ? (
                      <FolderGit2 size={18} className="ws-icon git" />
                    ) : (
                      <FolderOpen size={18} className="ws-icon blank" />
                    )}
                    <div className="workspace-item-meta">
                      <div className="workspace-item-name">
                        {ws.name}
                        <span className={`ws-badge ${ws.cloned ? 'git' : 'blank'}`}>
                          {ws.repoFullName || (ws.cloned ? 'Git Repo' : 'Blank')}
                        </span>
                        {ws.cloned && ws.branch && (
                          <span className="ws-badge branch">
                            <GitBranch size={10} /> {ws.branch}
                          </span>
                        )}
                      </div>
                      <div className="workspace-item-path" title={ws.path}>
                        {ws.path}
                      </div>
                    </div>
                  </div>
                  <ArrowRight size={16} className="ws-arrow" />
                </button>
              ))}
            </div>
          )}
        </section>
      </main>
    </div>
  );
}
