import { useMemo, useState } from 'react';
import { ChevronDown, ChevronRight, FileCode2, FileJson, FileText, Folder, FolderOpen } from 'lucide-react';

function buildTree(entries) {
  const root = { name: '', path: '', type: 'dir', children: new Map() };

  for (const rawEntry of entries) {
    const isDir = rawEntry.endsWith('/');
    const clean = isDir ? rawEntry.slice(0, -1) : rawEntry;
    if (!clean) continue;

    const parts = clean.split('/');
    let node = root;
    let runningPath = '';

    for (let i = 0; i < parts.length; i++) {
      const part = parts[i];
      runningPath = runningPath ? `${runningPath}/${part}` : part;
      const leafIsDir = i < parts.length - 1 || isDir;

      if (!node.children.has(part)) {
        node.children.set(part, {
          name: part,
          path: runningPath,
          type: leafIsDir ? 'dir' : 'file',
          children: new Map(),
        });
      }
      node = node.children.get(part);
    }
  }

  const toSortedArray = (dirNode) =>
    Array.from(dirNode.children.values())
      .sort((a, b) => {
        if (a.type !== b.type) return a.type === 'dir' ? -1 : 1;
        return a.name.localeCompare(b.name);
      })
      .map((child) => ({
        ...child,
        children: child.type === 'dir' ? toSortedArray(child) : [],
      }));

  return toSortedArray(root);
}

function FileIcon({ name }) {
  const lower = name.toLowerCase();
  if (lower.endsWith('.java') || lower.endsWith('.kt')) {
    return <FileCode2 size={14} className="fi-java" />;
  }
  if (lower.endsWith('.js') || lower.endsWith('.jsx') || lower.endsWith('.ts') || lower.endsWith('.tsx')) {
    return <FileCode2 size={14} className="fi-js" />;
  }
  if (lower.endsWith('.json') || lower.endsWith('.xml') || lower.endsWith('.yml') || lower.endsWith('.yaml')) {
    return <FileJson size={14} className="fi-config" />;
  }
  return <FileText size={14} className="fi-text" />;
}

function TreeNode({ node, depth, activePath, expanded, onToggle, onSelectFile }) {
  const isDir = node.type === 'dir';
  const isOpen = expanded.has(node.path);
  const isActive = !isDir && node.path === activePath;

  return (
    <>
      <button
        type="button"
        className={`tree-row ${isActive ? 'active' : ''}`}
        style={{ paddingLeft: `${10 + depth * 14}px` }}
        onClick={() => (isDir ? onToggle(node.path) : onSelectFile(node.path))}
        title={node.path}
      >
        {isDir ? (
          <>
            {isOpen ? <ChevronDown size={13} className="tree-chevron" /> : <ChevronRight size={13} className="tree-chevron" />}
            {isOpen ? <FolderOpen size={14} className="fi-folder" /> : <Folder size={14} className="fi-folder" />}
          </>
        ) : (
          <>
            <span className="tree-chevron-spacer" />
            <FileIcon name={node.name} />
          </>
        )}
        <span className="tree-label">{node.name}</span>
      </button>
      {isDir && isOpen && node.children.map((child) => (
        <TreeNode
          key={child.path}
          node={child}
          depth={depth + 1}
          activePath={activePath}
          expanded={expanded}
          onToggle={onToggle}
          onSelectFile={onSelectFile}
        />
      ))}
    </>
  );
}

export default function FileTree({ entries, activePath, onSelectFile, loading, error }) {
  const tree = useMemo(() => buildTree(entries || []), [entries]);
  const [expanded, setExpanded] = useState(() => new Set(['src', 'src/main', 'src/main/java']));

  const toggle = (dirPath) => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(dirPath)) {
        next.delete(dirPath);
      } else {
        next.add(dirPath);
      }
      return next;
    });
  };

  if (loading) {
    return <div className="sidebar-message">Loading files...</div>;
  }
  if (error) {
    return <div className="sidebar-message error">{error}</div>;
  }
  if (tree.length === 0) {
    return (
      <div className="sidebar-message">
        Empty workspace. Send a requirement to Copilot on the right to generate files.
      </div>
    );
  }

  return (
    <div className="tree-container">
      {tree.map((node) => (
        <TreeNode
          key={node.path}
          node={node}
          depth={0}
          activePath={activePath}
          expanded={expanded}
          onToggle={toggle}
          onSelectFile={onSelectFile}
        />
      ))}
    </div>
  );
}
