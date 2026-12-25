import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ArrowLeft,
  PanelLeft,
  PanelRight,
  RefreshCw,
  Sparkles,
} from 'lucide-react';
import { getWorkspaceFiles, readWorkspaceFile, saveWorkspaceFile } from '../api.js';
import FileTree from '../components/FileTree.jsx';
import CodeEditor from '../components/CodeEditor.jsx';
import CopilotPanel from '../components/CopilotPanel.jsx';

export default function IdePage({ workspaceId, onBack }) {
  const [entries, setEntries] = useState([]);
  const [treeLoading, setTreeLoading] = useState(true);
  const [treeError, setTreeError] = useState('');

  const [tabs, setTabs] = useState([]);
  const [activePath, setActivePath] = useState(null);
  const [editorError, setEditorError] = useState('');
  const [saving, setSaving] = useState(false);

  const [showExplorer, setShowExplorer] = useState(true);
  const [showCopilot, setShowCopilot] = useState(true);
  const [statusMessage, setStatusMessage] = useState('Ready');
  const refreshTimerRef = useRef(null);

  useEffect(() => () => {
    if (refreshTimerRef.current) clearTimeout(refreshTimerRef.current);
  }, []);

  const loadFiles = useCallback(async () => {
    setTreeLoading(true);
    setTreeError('');
    try {
      const data = await getWorkspaceFiles(workspaceId);
      setEntries(Array.isArray(data?.entries) ? data.entries : []);
    } catch (err) {
      setTreeError(err.message || 'Failed to load workspace files.');
    } finally {
      setTreeLoading(false);
    }
  }, [workspaceId]);

  useEffect(() => {
    setTabs([]);
    setActivePath(null);
    setEditorError('');
    loadFiles();
  }, [loadFiles]);

  const openFile = useCallback(async (path) => {
    setEditorError('');
    const existing = tabs.find((t) => t.path === path);
    if (existing) {
      setActivePath(path);
      return;
    }
    setStatusMessage(`Opening ${path}...`);
    try {
      const data = await readWorkspaceFile(workspaceId, path);
      setTabs((prev) => {
        if (prev.some((t) => t.path === path)) return prev;
        return [...prev, { path, content: data.content, savedContent: data.content, dirty: false }];
      });
      setActivePath(path);
      setStatusMessage('Ready');
    } catch (err) {
      setEditorError(err.message || `Failed to open ${path}`);
      setStatusMessage('Error opening file');
    }
  }, [tabs, workspaceId]);

  const closeTab = (path) => {
    setTabs((prev) => {
      const idx = prev.findIndex((t) => t.path === path);
      const next = prev.filter((t) => t.path !== path);
      if (activePath === path) {
        const fallback = next[idx] || next[idx - 1] || null;
        setActivePath(fallback ? fallback.path : null);
      }
      return next;
    });
  };

  const changeContent = (path, content) => {
    setTabs((prev) =>
      prev.map((tab) =>
        tab.path === path
          ? { ...tab, content, dirty: content !== tab.savedContent }
          : tab
      )
    );
  };

  const saveTab = async (path) => {
    const tab = tabs.find((t) => t.path === path);
    if (!tab) return;
    setSaving(true);
    setEditorError('');
    setStatusMessage(`Saving ${path}...`);
    try {
      await saveWorkspaceFile(workspaceId, path, tab.content);
      setTabs((prev) =>
        prev.map((t) =>
          t.path === path ? { ...t, savedContent: t.content, dirty: false } : t
        )
      );
      setStatusMessage(`Saved ${path}`);
    } catch (err) {
      setEditorError(err.message || `Failed to save ${path}`);
      setStatusMessage('Save failed');
    } finally {
      setSaving(false);
    }
  };

  const handleFileChanged = useCallback((path, action) => {
    setStatusMessage(`${action || 'UPDATED'} ${path}`);
    if (refreshTimerRef.current) clearTimeout(refreshTimerRef.current);
    refreshTimerRef.current = setTimeout(() => {
      loadFiles();
    }, 250);
  }, [loadFiles]);

  const handlePipelineComplete = async (result) => {
    setStatusMessage(`Pipeline finished: ${result.pipelineStatus}`);
    await loadFiles();
    // Refresh clean open tabs so agent edits show up immediately.
    const cleanTabs = tabs.filter((t) => !t.dirty);
    for (const tab of cleanTabs) {
      try {
        const updated = await readWorkspaceFile(workspaceId, tab.path);
        setTabs((prev) =>
          prev.map((t) =>
            t.path === tab.path && !t.dirty
              ? { ...t, content: updated.content, savedContent: updated.content }
              : t
          )
        );
      } catch {
        // File may have been deleted by the Developer Agent.
      }
    }
  };

  const activeTab = tabs.find((t) => t.path === activePath) || null;

  return (
    <div className="ide-shell">
      <header className="title-bar">
        <div className="title-left">
          <button type="button" className="title-btn" onClick={onBack} title="Back to workspaces">
            <ArrowLeft size={14} />
            <span>Workspaces</span>
          </button>
          <span className="title-divider">|</span>
          <Sparkles size={15} className="brand-icon" />
          <span className="title-brand">CodePilot</span>
          <span className="title-workspace">{workspaceId}</span>
        </div>
        <div className="title-right">
          <button
            type="button"
            className={`icon-btn ${showExplorer ? 'active' : ''}`}
            onClick={() => setShowExplorer((v) => !v)}
            title="Toggle Explorer"
          >
            <PanelLeft size={15} />
          </button>
          <button
            type="button"
            className={`icon-btn ${showCopilot ? 'active' : ''}`}
            onClick={() => setShowCopilot((v) => !v)}
            title="Toggle Copilot"
          >
            <PanelRight size={15} />
          </button>
        </div>
      </header>

      <div className="ide-body">
        {showExplorer && (
          <aside className="explorer-pane">
            <div className="pane-header">
              <span>EXPLORER</span>
              <button
                type="button"
                className="icon-btn"
                onClick={loadFiles}
                title="Refresh files"
                disabled={treeLoading}
              >
                <RefreshCw size={13} className={treeLoading ? 'spin' : ''} />
              </button>
            </div>
            <div className="explorer-root">{workspaceId}</div>
            <FileTree
              entries={entries}
              activePath={activePath}
              onSelectFile={openFile}
              loading={treeLoading}
              error={treeError}
            />
          </aside>
        )}

        <main className="center-pane">
          <CodeEditor
            workspaceId={workspaceId}
            tabs={tabs}
            activeTab={activeTab}
            onSelectTab={setActivePath}
            onCloseTab={closeTab}
            onChangeContent={changeContent}
            onSaveTab={saveTab}
            saving={saving}
            error={editorError}
          />
        </main>

        {showCopilot && (
          <CopilotPanel
            workspaceId={workspaceId}
            onPipelineComplete={handlePipelineComplete}
            onFileChanged={handleFileChanged}
            onOpenFile={openFile}
          />
        )}
      </div>

      <footer className="status-bar">
        <div className="status-left">
          <span>Workspace: {workspaceId}</span>
          <span>{statusMessage}</span>
        </div>
        <div className="status-right">
          {activeTab && <span>{activeTab.path}</span>}
          <span>UTF-8</span>
        </div>
      </footer>
    </div>
  );
}
