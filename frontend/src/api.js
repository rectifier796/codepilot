const API_BASE = '/api/v1';

async function request(url, options = {}) {
  const response = await fetch(url, {
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/json',
      ...(options.headers || {}),
    },
    ...options,
  });

  const text = await response.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = text;
    }
  }

  if (!response.ok) {
    const message = (data && typeof data === 'object' && data.message)
      ? data.message
      : `Request failed with HTTP ${response.status}`;
    throw new Error(message);
  }
  return data;
}

export function listWorkspaces() {
  return request(`${API_BASE}/workspaces`);
}

export function getGitHubStatus() {
  return request(`${API_BASE}/github/status`);
}

export function startGitHubConnect() {
  return request(`${API_BASE}/github/connect`);
}

export function startGitHubDeviceLogin() {
  return request(`${API_BASE}/github/device/start`, { method: 'POST' });
}

export function pollGitHubDeviceLogin() {
  return request(`${API_BASE}/github/device/poll`, { method: 'POST' });
}

export function disconnectGitHub() {
  return request(`${API_BASE}/github/connection`, { method: 'DELETE' });
}

export function listGitHubRepositories() {
  return request(`${API_BASE}/github/repositories`);
}

export function saveGitHubRepositorySelection(repositories) {
  return request(`${API_BASE}/github/repositories/selection`, {
    method: 'PUT',
    body: JSON.stringify({ repositories }),
  });
}

export function cloneGitHubRepositoryWorkspace(owner, repo, workspaceName) {
  const body = workspaceName && workspaceName.trim() ? { workspaceName: workspaceName.trim() } : {};
  return request(
    `${API_BASE}/github/repositories/${encodeURIComponent(owner)}/${encodeURIComponent(repo)}/workspace`,
    {
      method: 'POST',
      body: JSON.stringify(body),
    }
  );
}

export function listGitHubBranches(owner, repo) {
  return request(
    `${API_BASE}/github/repositories/${encodeURIComponent(owner)}/${encodeURIComponent(repo)}/branches`
  );
}

export function listUserWorkspaces() {
  return request(`${API_BASE}/github/workspaces`);
}

export function createUserWorkspace({ workspaceName, repoFullName, branch }) {
  return request(`${API_BASE}/github/workspaces`, {
    method: 'POST',
    body: JSON.stringify({
      workspaceName: workspaceName.trim(),
      repoFullName: repoFullName ? repoFullName.trim() : null,
      branch: branch ? branch.trim() : null,
    }),
  });
}

export function createWorkspace({ name, gitUrl }) {
  const body = { name: name.trim() };
  if (gitUrl && gitUrl.trim()) {
    body.gitUrl = gitUrl.trim();
  }
  return request(`${API_BASE}/workspaces`, {
    method: 'POST',
    body: JSON.stringify(body),
  });
}

export function getWorkspaceFiles(workspaceId) {
  return request(`${API_BASE}/workspaces/${encodeURIComponent(workspaceId)}/files?maxDepth=10`);
}

export function readWorkspaceFile(workspaceId, path) {
  return request(
    `${API_BASE}/workspaces/${encodeURIComponent(workspaceId)}/files/content?path=${encodeURIComponent(path)}`
  );
}

export function saveWorkspaceFile(workspaceId, path, content) {
  return request(`${API_BASE}/workspaces/${encodeURIComponent(workspaceId)}/files/content`, {
    method: 'PUT',
    body: JSON.stringify({ path, content }),
  });
}

export function runPipeline({ workspaceId, requirement, maxFixAttempts = 1 }) {
  return request(`${API_BASE}/pipeline/run`, {
    method: 'POST',
    body: JSON.stringify({ workspaceId, requirement, maxFixAttempts }),
  });
}

export async function streamPipeline({ workspaceId, requirement, maxFixAttempts = 1 }, onEvent, signal) {
  return streamSse(
    `${API_BASE}/pipeline/stream`,
    { workspaceId, requirement, maxFixAttempts },
    onEvent,
    signal
  );
}

export async function resumePipelineStream({ runId, answer }, onEvent, signal) {
  return streamSse(
    `${API_BASE}/pipeline/resume/stream`,
    { runId, answer },
    onEvent,
    signal
  );
}

async function streamSse(url, payload, onEvent, signal) {
  const response = await fetch(url, {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
    },
    body: JSON.stringify(payload),
    signal,
  });

  if (!response.ok) {
    const text = await response.text();
    let message = `Request failed with HTTP ${response.status}`;
    try {
      const parsed = JSON.parse(text);
      if (parsed?.message) message = parsed.message;
    } catch {
      if (text) message = text;
    }
    throw new Error(message);
  }

  if (!response.body) {
    throw new Error('Streaming is not supported in this browser.');
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  const dispatchBlock = (block) => {
    const lines = block.split(/\r?\n/);
    let eventName = 'message';
    const dataLines = [];
    for (const line of lines) {
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim();
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }
    if (dataLines.length === 0) return;
    const rawData = dataLines.join('\n');
    try {
      const parsed = JSON.parse(rawData);
      onEvent?.({ ...parsed, type: parsed.type || eventName });
    } catch {
      onEvent?.({ type: eventName, message: rawData, data: {} });
    }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const parts = buffer.split(/\r?\n\r?\n/);
    buffer = parts.pop() || '';
    for (const block of parts) {
      if (block.trim()) {
        dispatchBlock(block);
      }
    }
  }

  if (buffer.trim()) {
    dispatchBlock(buffer);
  }
}
