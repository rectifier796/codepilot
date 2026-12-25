import { useEffect, useMemo, useRef } from 'react';
import { Save, Sparkles, X } from 'lucide-react';
import hljs from 'highlight.js/lib/core';
import java from 'highlight.js/lib/languages/java';
import kotlin from 'highlight.js/lib/languages/kotlin';
import javascript from 'highlight.js/lib/languages/javascript';
import typescript from 'highlight.js/lib/languages/typescript';
import xml from 'highlight.js/lib/languages/xml';
import json from 'highlight.js/lib/languages/json';
import yaml from 'highlight.js/lib/languages/yaml';
import properties from 'highlight.js/lib/languages/properties';
import markdown from 'highlight.js/lib/languages/markdown';
import python from 'highlight.js/lib/languages/python';
import css from 'highlight.js/lib/languages/css';
import sql from 'highlight.js/lib/languages/sql';
import bash from 'highlight.js/lib/languages/bash';
import go from 'highlight.js/lib/languages/go';
import rust from 'highlight.js/lib/languages/rust';

hljs.registerLanguage('java', java);
hljs.registerLanguage('kotlin', kotlin);
hljs.registerLanguage('javascript', javascript);
hljs.registerLanguage('typescript', typescript);
hljs.registerLanguage('xml', xml);
hljs.registerLanguage('json', json);
hljs.registerLanguage('yaml', yaml);
hljs.registerLanguage('properties', properties);
hljs.registerLanguage('markdown', markdown);
hljs.registerLanguage('python', python);
hljs.registerLanguage('css', css);
hljs.registerLanguage('sql', sql);
hljs.registerLanguage('bash', bash);
hljs.registerLanguage('go', go);
hljs.registerLanguage('rust', rust);

function detectLanguage(path) {
  if (!path) return { label: 'Plain Text', id: null };
  const lower = path.toLowerCase();
  if (lower.endsWith('.java')) return { label: 'Java', id: 'java' };
  if (lower.endsWith('.kt') || lower.endsWith('.kts')) return { label: 'Kotlin', id: 'kotlin' };
  if (lower.endsWith('.ts') || lower.endsWith('.tsx')) return { label: 'TypeScript', id: 'typescript' };
  if (lower.endsWith('.js') || lower.endsWith('.jsx') || lower.endsWith('.mjs') || lower.endsWith('.cjs')) {
    return { label: 'JavaScript', id: 'javascript' };
  }
  if (lower.endsWith('.xml') || lower.endsWith('.svg')) return { label: 'XML', id: 'xml' };
  if (lower.endsWith('.html') || lower.endsWith('.htm')) return { label: 'HTML', id: 'xml' };
  if (lower.endsWith('.json')) return { label: 'JSON', id: 'json' };
  if (lower.endsWith('.md')) return { label: 'Markdown', id: 'markdown' };
  if (lower.endsWith('.properties') || lower.endsWith('.env')) return { label: 'Properties', id: 'properties' };
  if (lower.endsWith('.yml') || lower.endsWith('.yaml')) return { label: 'YAML', id: 'yaml' };
  if (lower.endsWith('.py')) return { label: 'Python', id: 'python' };
  if (lower.endsWith('.css')) return { label: 'CSS', id: 'css' };
  if (lower.endsWith('.sql')) return { label: 'SQL', id: 'sql' };
  if (lower.endsWith('.sh') || lower.endsWith('.bash')) return { label: 'Shell', id: 'bash' };
  if (lower.endsWith('.go')) return { label: 'Go', id: 'go' };
  if (lower.endsWith('.rs')) return { label: 'Rust', id: 'rust' };
  return { label: 'Plain Text', id: null };
}

function escapeHtml(text) {
  return text
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;');
}

function fileNameOf(path) {
  const parts = path.split('/');
  return parts[parts.length - 1];
}

export default function CodeEditor({
  workspaceId,
  tabs,
  activeTab,
  onSelectTab,
  onCloseTab,
  onChangeContent,
  onSaveTab,
  saving,
  error,
}) {
  const gutterRef = useRef(null);
  const preRef = useRef(null);
  const textareaRef = useRef(null);
  const tabBarRef = useRef(null);
  const activeTabRef = useRef(null);

  useEffect(() => {
    activeTabRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest', inline: 'nearest' });
  }, [activeTab?.path]);

  const handleTabBarWheel = (e) => {
    const tabBar = tabBarRef.current;
    if (!tabBar || e.deltaY === 0) return;
    if (tabBar.scrollWidth > tabBar.clientWidth) {
      e.preventDefault();
      tabBar.scrollLeft += e.deltaY;
    }
  };

  const language = detectLanguage(activeTab?.path);
  const content = activeTab?.content ?? '';

  const highlightedHtml = useMemo(() => {
    if (!activeTab) return '';
    // Keep trailing newline height identical to textarea.
    const source = content.endsWith('\n') ? `${content} ` : content;
    if (!language.id) {
      return escapeHtml(source);
    }
    try {
      return hljs.highlight(source, { language: language.id, ignoreIllegals: true }).value;
    } catch {
      return escapeHtml(source);
    }
  }, [activeTab, content, language.id]);

  const handleScroll = () => {
    const textarea = textareaRef.current;
    if (!textarea) return;
    if (gutterRef.current) {
      gutterRef.current.scrollTop = textarea.scrollTop;
    }
    if (preRef.current) {
      preRef.current.scrollTop = textarea.scrollTop;
      preRef.current.scrollLeft = textarea.scrollLeft;
    }
  };

  const handleKeyDown = (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') {
      e.preventDefault();
      if (activeTab && activeTab.dirty) {
        onSaveTab(activeTab.path);
      }
      return;
    }
    if (e.key === 'Tab' && activeTab) {
      e.preventDefault();
      const target = e.target;
      const start = target.selectionStart;
      const end = target.selectionEnd;
      const next = `${activeTab.content.slice(0, start)}    ${activeTab.content.slice(end)}`;
      onChangeContent(activeTab.path, next);
      requestAnimationFrame(() => {
        if (textareaRef.current) {
          textareaRef.current.selectionStart = start + 4;
          textareaRef.current.selectionEnd = start + 4;
        }
      });
    }
  };

  if (!activeTab) {
    return (
      <div className="editor-empty">
        <Sparkles size={34} className="welcome-icon" />
        <h2>{workspaceId}</h2>
        <p>Select a file from the Explorer on the left to inspect or edit code.</p>
        <p className="muted">Or send a requirement to CodePilot Copilot on the right.</p>
      </div>
    );
  }

  const lines = content.split('\n');

  return (
    <div className="editor-pane">
      <div className="tab-bar" ref={tabBarRef} onWheel={handleTabBarWheel}>
        {tabs.map((tab) => {
          const isActive = tab.path === activeTab.path;
          return (
            <div
              key={tab.path}
              ref={isActive ? activeTabRef : null}
              className={`editor-tab ${isActive ? 'active' : ''}`}
              onClick={() => onSelectTab(tab.path)}
              title={tab.path}
            >
              <span className="tab-name">{fileNameOf(tab.path)}</span>
              {tab.dirty && <span className="tab-dirty" title="Unsaved changes" />}
              <button
                type="button"
                className="tab-close"
                onClick={(e) => {
                  e.stopPropagation();
                  onCloseTab(tab.path);
                }}
                aria-label={`Close ${tab.path}`}
              >
                <X size={13} />
              </button>
            </div>
          );
        })}
      </div>

      <div className="editor-breadcrumb">
        <span className="breadcrumb-path">{activeTab.path.split('/').join('  ›  ')}</span>
        <div className="breadcrumb-actions">
          <span className="breadcrumb-meta">
            {language.label} · {lines.length} lines
          </span>
          <button
            type="button"
            className="save-btn"
            onClick={() => onSaveTab(activeTab.path)}
            disabled={!activeTab.dirty || saving}
            title="Save (Ctrl+S)"
          >
            <Save size={13} />
            <span>{saving ? 'Saving...' : 'Save'}</span>
          </button>
        </div>
      </div>

      {error && <div className="editor-error">{error}</div>}

      <div className="editor-surface">
        <div className="editor-gutter" ref={gutterRef} aria-hidden="true">
          {lines.map((_, idx) => (
            <div key={idx} className="gutter-line">
              {idx + 1}
            </div>
          ))}
        </div>
        <div className="editor-code-wrap">
          <pre className="editor-highlight" ref={preRef} aria-hidden="true">
            <code
              className={language.id ? `language-${language.id}` : ''}
              dangerouslySetInnerHTML={{ __html: highlightedHtml }}
            />
          </pre>
          <textarea
            ref={textareaRef}
            className="editor-textarea"
            value={content}
            onChange={(e) => onChangeContent(activeTab.path, e.target.value)}
            onScroll={handleScroll}
            onKeyDown={handleKeyDown}
            spellCheck={false}
            autoCapitalize="off"
            autoComplete="off"
            autoCorrect="off"
            wrap="off"
          />
        </div>
      </div>
    </div>
  );
}
