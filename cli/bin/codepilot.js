#!/usr/bin/env node
import { spawn } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline/promises';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const DEFAULT_BASE_URL = process.env.CODEPILOT_URL || 'http://localhost:8080';
const CONFIG_DIR = path.join(os.homedir(), '.codepilot');
const SESSION_FILE = path.join(CONFIG_DIR, 'session.json');
const USER_CONFIG_FILE = path.join(CONFIG_DIR, 'config.properties');
const SERVER_LOG = path.join(CONFIG_DIR, 'server.log');
const USER_WORKSPACE_DIR = path.join(CONFIG_DIR, 'workspace');
const USER_STATE_FILE = path.join(CONFIG_DIR, 'data', 'github-app-state.json');

// ANSI color helpers (disabled when NO_COLOR is set or stdout is not a TTY)
const useColor = !process.env.NO_COLOR && process.stdout.isTTY;
const c = {
  reset: useColor ? '\x1b[0m' : '',
  bold: useColor ? '\x1b[1m' : '',
  dim: useColor ? '\x1b[2m' : '',
  cyan: useColor ? '\x1b[36m' : '',
  green: useColor ? '\x1b[32m' : '',
  yellow: useColor ? '\x1b[33m' : '',
  red: useColor ? '\x1b[31m' : '',
  blue: useColor ? '\x1b[34m' : '',
  magenta: useColor ? '\x1b[35m' : '',
};

const NODE_LABELS = {
  validate_workspace: 'Validate Workspace',
  validate_requirement: 'Validate Requirement',
  explainer_agent: 'Explainer Agent',
  pm_agent: 'PM Agent',
  architect_agent: 'Tech Architect',
  developer_agent: 'Developer Agent',
  tester_agent: 'Tester & Coverage',
  create_pr: 'Create Pull Request',
};

function parseArgs(argv) {
  const opts = {
    url: DEFAULT_BASE_URL.replace(/\/+$/, ''),
    dir: process.cwd(),
    retries: 1,
    autoStart: true,
    help: false,
    positionals: [],
  };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '-h' || arg === '--help') {
      opts.help = true;
    } else if (arg === '--dir' && argv[i + 1]) {
      opts.dir = path.resolve(argv[++i]);
    } else if (arg === '--url' && argv[i + 1]) {
      opts.url = argv[++i].replace(/\/+$/, '');
    } else if (arg === '--retries' && argv[i + 1]) {
      const parsed = Number.parseInt(argv[++i], 10);
      if (!Number.isNaN(parsed)) opts.retries = Math.max(0, Math.min(3, parsed));
    } else if (arg === '--no-start') {
      opts.autoStart = false;
    } else {
      opts.positionals.push(arg);
    }
  }
  return opts;
}

function printHelp() {
  console.log(`
${c.bold}${c.cyan}CodePilot CLI${c.reset} — Run AI multi-agent coding directly in your terminal / VS Code

${c.bold}Usage:${c.reset}
  codepilot                          Start interactive session in the current folder
  codepilot "<requirement>"          Run a requirement or project question once
  codepilot config                   Set your OpenAI API key (stored in ~/.codepilot/config.properties)
  codepilot login                    Connect GitHub via zero-secret Device Flow
  codepilot status                   Show backend, GitHub, and workspace status
  codepilot logout                   Disconnect GitHub session

${c.bold}Options:${c.reset}
  --dir <path>       Target project directory (default: current directory)
  --retries <0-3>    Max Developer <-> Tester retry attempts (default: 1)
  --url <url>        CodePilot backend URL (default: ${DEFAULT_BASE_URL})
  --no-start         Do not auto-start local Spring Boot backend
  -h, --help         Show this help message

${c.bold}Examples:${c.reset}
  cd my-spring-app
  codepilot "explain how AddController works"
  codepilot "add input validation and unit tests for POST /api/add"
  codepilot --retries 2
`);
}

function getOrCreateSessionId() {
  try {
    if (fs.existsSync(SESSION_FILE)) {
      const parsed = JSON.parse(fs.readFileSync(SESSION_FILE, 'utf8'));
      if (parsed && typeof parsed.sessionId === 'string' && parsed.sessionId.trim()) {
        return parsed.sessionId.trim();
      }
    }
  } catch {
    // Regenerate corrupt session file.
  }
  fs.mkdirSync(CONFIG_DIR, { recursive: true });
  const sessionId = crypto.randomUUID();
  fs.writeFileSync(SESSION_FILE, JSON.stringify({ sessionId }, null, 2), 'utf8');
  return sessionId;
}

async function apiRequest(baseUrl, sessionId, route, options = {}) {
  const response = await fetch(`${baseUrl}${route}`, {
    ...options,
    headers: {
      'Content-Type': 'application/json',
      'X-CodePilot-User': sessionId,
      ...(options.headers || {}),
    },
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
    const msg = data && typeof data === 'object' && data.message
      ? data.message
      : `HTTP ${response.status}`;
    throw new Error(msg);
  }
  return data;
}

async function isBackendUp(baseUrl) {
  try {
    const res = await fetch(`${baseUrl}/api/v1/github/status`, { signal: AbortSignal.timeout(1500) });
    return res.ok;
  } catch {
    return false;
  }
}

function readUserConfig() {
  const map = {};
  if (!fs.existsSync(USER_CONFIG_FILE)) return map;
  const lines = fs.readFileSync(USER_CONFIG_FILE, 'utf8').split(/\r?\n/);
  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const eq = trimmed.indexOf('=');
    if (eq > 0) {
      map[trimmed.slice(0, eq).trim()] = trimmed.slice(eq + 1).trim();
    }
  }
  return map;
}

function writeUserConfig(map) {
  fs.mkdirSync(CONFIG_DIR, { recursive: true });
  const lines = Object.entries(map).map(([k, v]) => `${k}=${v}`);
  fs.writeFileSync(USER_CONFIG_FILE, lines.join('\n') + '\n', 'utf8');
}

function hasOpenAiKeyConfigured() {
  if (process.env.OPENAI_API_KEY && process.env.OPENAI_API_KEY.trim()) return true;
  const cfg = readUserConfig();
  return Boolean(cfg['spring.ai.openai.api-key']);
}

async function cmdConfig(interactiveRl) {
  const ownRl = !interactiveRl;
  const rl = interactiveRl || readline.createInterface({ input: process.stdin, output: process.stdout });
  const cfg = readUserConfig();
  try {
    console.log(`\n${c.bold}${c.cyan}CodePilot Local Configuration${c.reset} ${c.dim}(${USER_CONFIG_FILE})${c.reset}`);
    const existingKey = cfg['spring.ai.openai.api-key'] ? 'configured' : 'not set';
    const apiKey = (await rl.question(`OpenAI API Key [${existingKey}] (Enter to keep): `)).trim();
    if (apiKey) cfg['spring.ai.openai.api-key'] = apiKey;

    const currentModel = cfg['spring.ai.openai.responses.model'] || 'gpt-5.4';
    const model = (await rl.question(`OpenAI Model [${currentModel}]: `)).trim();
    cfg['spring.ai.openai.responses.model'] = model || currentModel;

    writeUserConfig(cfg);
    console.log(`${c.green}✓ Saved configuration to ${USER_CONFIG_FILE}${c.reset}\n`);
  } finally {
    if (ownRl) rl.close();
  }
}

function findPackagedServer() {
  const exeDir = path.dirname(process.execPath);
  const candidates = [
    path.join(exeDir, 'server', 'CodePilotServer.exe'),
    path.join(exeDir, 'server', 'bin', 'CodePilotServer'),
    path.resolve(__dirname, '..', '..', 'server', 'CodePilotServer.exe'),
    path.resolve(__dirname, '..', '..', 'dist', 'CodePilot', 'server', 'CodePilotServer.exe'),
  ];
  for (const file of candidates) {
    if (fs.existsSync(file)) return file;
  }
  return null;
}

function findPackagedJar() {
  const exeDir = path.dirname(process.execPath);
  const candidates = [
    path.join(exeDir, 'CodePilot.jar'),
    path.resolve(__dirname, '..', '..', 'CodePilot.jar'),
  ];
  for (const file of candidates) {
    if (fs.existsSync(file)) return file;
  }
  return null;
}

function findProjectRoot() {
  const envHome = process.env.CODEPILOT_HOME;
  const candidates = [
    envHome,
    path.resolve(__dirname, '..', '..'),
  ].filter(Boolean);
  for (const dir of candidates) {
    if (fs.existsSync(path.join(dir, 'pom.xml')) && (fs.existsSync(path.join(dir, 'mvnw.cmd')) || fs.existsSync(path.join(dir, 'mvnw')))) {
      return dir;
    }
  }
  return null;
}

function buildServerRuntimeArgs() {
  const toSlash = (p) => p.replace(/\\/g, '/');
  return [
    `--spring.config.additional-location=optional:file:${toSlash(USER_CONFIG_FILE)}`,
    `--codepilot.workspace.root-dir=${toSlash(USER_WORKSPACE_DIR)}`,
    `--codepilot.github.state-file-path=${toSlash(USER_STATE_FILE)}`,
  ];
}

async function ensureBackendRunning(opts) {
  if (await isBackendUp(opts.url)) {
    return true;
  }
  if (!opts.autoStart || (!opts.url.includes('localhost') && !opts.url.includes('127.0.0.1'))) {
    console.error(`${c.red}CodePilot backend is not running at ${opts.url}.${c.reset}`);
    console.error(`Start it with: ${c.dim}.\\mvnw.cmd spring-boot:run${c.reset} (Windows) or ${c.dim}./mvnw spring-boot:run${c.reset} (macOS/Linux)`);
    return false;
  }

  const packagedServer = findPackagedServer();
  const packagedJar = findPackagedJar();
  const root = findProjectRoot();

  if ((packagedServer || packagedJar) && !hasOpenAiKeyConfigured()) {
    console.log(`${c.yellow}First-time setup: enter your OpenAI API key (stored only on your machine).${c.reset}`);
    await cmdConfig(null);
  }

  fs.mkdirSync(CONFIG_DIR, { recursive: true });
  const logFd = fs.openSync(SERVER_LOG, 'a');
  const runtimeArgs = buildServerRuntimeArgs();
  let child;

  if (packagedServer) {
    console.log(`${c.dim}Starting bundled CodePilot server... (logs: ${SERVER_LOG})${c.reset}`);
    child = spawn(packagedServer, runtimeArgs, {
      cwd: CONFIG_DIR,
      detached: true,
      windowsHide: true,
      stdio: ['ignore', logFd, logFd],
    });
  } else if (packagedJar) {
    console.log(`${c.dim}Starting CodePilot.jar... (logs: ${SERVER_LOG})${c.reset}`);
    child = spawn('java', ['-jar', packagedJar, ...runtimeArgs], {
      cwd: CONFIG_DIR,
      detached: true,
      windowsHide: true,
      stdio: ['ignore', logFd, logFd],
    });
  } else if (root) {
    const isWin = process.platform === 'win32';
    const cmd = isWin ? path.join(root, 'mvnw.cmd') : path.join(root, 'mvnw');
    console.log(`${c.dim}Starting CodePilot backend from ${root}... (logs: ${SERVER_LOG})${c.reset}`);
    child = spawn(cmd, ['spring-boot:run'], {
      cwd: root,
      detached: true,
      shell: isWin,
      stdio: ['ignore', logFd, logFd],
    });
  } else {
    console.error(`${c.red}CodePilot backend is not running at ${opts.url}.${c.reset}`);
    console.error(`Set ${c.cyan}CODEPILOT_HOME${c.reset} to your CodePilot repo folder or start the backend manually.`);
    return false;
  }

  child.unref();

  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    await new Promise((r) => setTimeout(r, 1500));
    if (await isBackendUp(opts.url)) {
      console.log(`${c.green}✓ CodePilot backend ready at ${opts.url}${c.reset}\n`);
      return true;
    }
    process.stdout.write(`${c.dim}.${c.reset}`);
  }
  console.error(`\n${c.red}Timed out waiting for backend. Check logs at ${SERVER_LOG}${c.reset}`);
  return false;
}

function openBrowser(url) {
  try {
    if (process.platform === 'win32') {
      spawn('cmd', ['/c', 'start', '', url], { detached: true, stdio: 'ignore' }).unref();
    } else if (process.platform === 'darwin') {
      spawn('open', [url], { detached: true, stdio: 'ignore' }).unref();
    } else {
      spawn('xdg-open', [url], { detached: true, stdio: 'ignore' }).unref();
    }
  } catch {
    // User can open the printed URL manually.
  }
}

async function cmdLogin(opts, sessionId) {
  const started = await apiRequest(opts.url, sessionId, '/api/v1/github/device/start', { method: 'POST' });
  console.log(`\n${c.bold}${c.cyan}GitHub Device Login${c.reset}`);
  console.log(`  1. Open:  ${c.blue}${started.verificationUri}${c.reset}`);
  console.log(`  2. Enter: ${c.bold}${c.yellow}${started.userCode}${c.reset}\n`);
  openBrowser(started.verificationUri);

  let interval = Math.max(started.interval || 5, 2);
  while (true) {
    await new Promise((r) => setTimeout(r, interval * 1000));
    const poll = await apiRequest(opts.url, sessionId, '/api/v1/github/device/poll', { method: 'POST' });
    if (poll.status === 'CONNECTED') {
      console.log(`${c.green}✓ Connected to GitHub as @${poll.githubLogin}${c.reset}\n`);
      return;
    }
    if (poll.status === 'PENDING' || poll.status === 'SLOW_DOWN') {
      if (poll.interval) interval = Math.max(poll.interval, 2);
      process.stdout.write(`${c.dim}.${c.reset}`);
      continue;
    }
    throw new Error(poll.message || 'GitHub login failed.');
  }
}

async function cmdStatus(opts, sessionId) {
  const status = await apiRequest(opts.url, sessionId, '/api/v1/github/status');
  const ws = await apiRequest(opts.url, sessionId, '/api/v1/workspaces/register-local', {
    method: 'POST',
    body: JSON.stringify({ path: opts.dir }),
  });
  console.log(`${c.bold}Backend:${c.reset}   ${c.green}online${c.reset} (${opts.url})`);
  console.log(`${c.bold}GitHub:${c.reset}    ${status.connected ? `${c.green}connected as @${status.githubLogin || 'github'}${c.reset}` : `${c.yellow}not connected${c.reset} (run: codepilot login)`}`);
  console.log(`${c.bold}Workspace:${c.reset} ${ws.name} ${c.dim}(${ws.path})${c.reset}`);
  console.log(`${c.bold}Git repo:${c.reset}  ${ws.cloned ? 'yes' : 'no'}`);
}

async function cmdLogout(opts, sessionId) {
  await apiRequest(opts.url, sessionId, '/api/v1/github/connection', { method: 'DELETE' });
  console.log(`${c.green}✓ Disconnected GitHub session.${c.reset}`);
}

function formatDuration(ms) {
  if (ms == null) return '';
  return ms < 1000 ? `${ms}ms` : `${(ms / 1000).toFixed(1)}s`;
}

async function streamSse(baseUrl, sessionId, route, payload, onEvent) {
  const response = await fetch(`${baseUrl}${route}`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      'X-CodePilot-User': sessionId,
    },
    body: JSON.stringify(payload),
  });

  if (!response.ok) {
    const text = await response.text();
    let msg = `HTTP ${response.status}`;
    try {
      const parsed = JSON.parse(text);
      if (parsed?.message) msg = parsed.message;
    } catch {
      if (text) msg = text;
    }
    throw new Error(msg);
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  const dispatch = (block) => {
    const lines = block.split(/\r?\n/);
    let eventName = 'message';
    const dataLines = [];
    for (const line of lines) {
      if (line.startsWith('event:')) eventName = line.slice(6).trim();
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart());
    }
    if (dataLines.length === 0) return;
    const raw = dataLines.join('\n');
    try {
      const parsed = JSON.parse(raw);
      onEvent({ ...parsed, type: parsed.type || eventName });
    } catch {
      onEvent({ type: eventName, message: raw, data: {} });
    }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const parts = buffer.split(/\r?\n\r?\n/);
    buffer = parts.pop() || '';
    for (const part of parts) {
      if (part.trim()) dispatch(part);
    }
  }
  if (buffer.trim()) dispatch(buffer);
}

function renderEvent(event) {
  const { type, node, message, data = {} } = event;
  const label = NODE_LABELS[node] || node;

  if (type === 'node_started') {
    console.log(`\n${c.cyan}▶ ${label}${c.reset} ${c.dim}${message || ''}${c.reset}`);
  } else if (type === 'tool_call') {
    console.log(`  ${c.dim}↳ ${data.tool || 'tool'}${data.detail ? ` ${data.detail}` : ''}${c.reset}`);
  } else if (type === 'file_changed') {
    console.log(`  ${c.magenta}✎ ${data.action || 'UPDATED'} ${data.path || ''}${c.reset}`);
  } else if (type === 'retry') {
    console.log(`  ${c.yellow}↻ ${message || 'Retrying...'}${c.reset}`);
  } else if (type === 'node_completed') {
    const status = data.status || 'READY';
    const color = status === 'REJECTED' || status === 'FAILED' || status === 'BLOCKED' || status === 'FAILED_VERIFICATION'
      ? c.red
      : status === 'NEEDS_CLARIFICATION' || status === 'SKIPPED'
        ? c.yellow
        : c.green;
    const icon = color === c.red ? '✗' : color === c.yellow ? '!' : '✓';
    const dur = data.durationMs != null ? ` ${c.dim}(${formatDuration(data.durationMs)})${c.reset}` : '';
    console.log(`${color}${icon} ${label}${c.reset}${dur}${data.summary ? ` ${c.dim}— ${data.summary.replace(/\s+/g, ' ').slice(0, 140)}${c.reset}` : ''}`);
  } else if (type === 'pipeline_error') {
    console.error(`\n${c.red}✗ Error: ${message}${c.reset}`);
  }
}

function renderFinalResponse(res) {
  if (!res) return;
  const status = res.pipelineStatus;

  if (status === 'EXPLAINED' && res.explainerResponse) {
    const exp = res.explainerResponse;
    console.log(`\n${c.bold}${c.cyan}${exp.title || 'Project Explanation'}${c.reset}\n`);
    console.log(exp.answer || '');
    if (exp.keyFiles?.length) {
      console.log(`\n${c.bold}Key Files:${c.reset}`);
      for (const f of exp.keyFiles) console.log(`  ${c.dim}- ${f}${c.reset}`);
    }
    console.log('');
    return;
  }

  if (status === 'REJECTED') {
    console.log(`\n${c.red}${c.bold}REJECTED:${c.reset} ${res.stopReason || 'Request was rejected.'}\n`);
    return;
  }

  if (status === 'NEEDS_CLARIFICATION') {
    console.log(`\n${c.yellow}${c.bold}${res.clarificationSource || 'Agent'} needs clarification:${c.reset}`);
    (res.clarificationQuestions || []).forEach((q, i) => console.log(`  ${i + 1}. ${q}`));
    console.log('');
    return;
  }

  const badgeColor = status === 'COMPLETED' ? c.green : c.red;
  console.log(`\n${badgeColor}${c.bold}Status: ${status}${c.reset}`);

  const report = res.testerResponse?.testExecutionReport || res.developerResponse?.verificationReport;
  if (report) {
    const bText = report.buildAttempted ? (report.buildSucceeded ? 'PASS' : `FAIL (${report.buildErrorCount})`) : 'SKIPPED';
    const tText = report.testsAttempted ? `${report.passedTests}/${report.totalTests} passed` : 'SKIPPED';
    console.log(`  Build: ${bText} | Tests: ${tText}`);
  }

  if (res.prResult) {
    if (res.prResult.created && res.prResult.prUrl) {
      console.log(`  ${c.green}PR #${res.prResult.prNumber}:${c.reset} ${c.blue}${res.prResult.prUrl}${c.reset}`);
    } else {
      console.log(`  ${c.dim}PR (${res.prResult.status}): ${res.prResult.message}${c.reset}`);
    }
  }

  if (status !== 'COMPLETED' && res.stopReason) {
    console.log(`  ${c.red}${res.stopReason}${c.reset}`);
  }
  console.log('');
}

async function executePromptWithClarification(opts, sessionId, workspaceId, requirement, rl) {
  let finalResponse = null;
  await streamSse(
    opts.url,
    sessionId,
    '/api/v1/pipeline/stream',
    { workspaceId, requirement, maxFixAttempts: opts.retries },
    (event) => {
      renderEvent(event);
      if (event.type === 'pipeline_completed') {
        finalResponse = event.data?.response || null;
      }
    }
  );
  renderFinalResponse(finalResponse);

  while (finalResponse?.pipelineStatus === 'NEEDS_CLARIFICATION' && finalResponse.runId) {
    const currentRunId = finalResponse.runId;
    const ownRl = !rl;
    const promptRl = rl || readline.createInterface({ input: process.stdin, output: process.stdout });
    let answer;
    try {
      answer = (await promptRl.question(`${c.yellow}Clarification answer (Enter to cancel) > ${c.reset}`)).trim();
    } finally {
      if (ownRl) promptRl.close();
    }
    if (!answer) break;

    let resumed = null;
    await streamSse(
      opts.url,
      sessionId,
      '/api/v1/pipeline/resume/stream',
      { runId: currentRunId, answer },
      (event) => {
        renderEvent(event);
        if (event.type === 'pipeline_completed') {
          resumed = event.data?.response || null;
        }
      }
    );
    finalResponse = resumed;
    renderFinalResponse(finalResponse);
  }
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  if (opts.help) {
    printHelp();
    return;
  }

  const cmd = opts.positionals[0];
  if (cmd === 'config') {
    await cmdConfig(null);
    return;
  }

  const ready = await ensureBackendRunning(opts);
  if (!ready) process.exit(1);

  const sessionId = getOrCreateSessionId();

  if (cmd === 'login') {
    await cmdLogin(opts, sessionId);
    return;
  }
  if (cmd === 'status') {
    await cmdStatus(opts, sessionId);
    return;
  }
  if (cmd === 'logout') {
    await cmdLogout(opts, sessionId);
    return;
  }

  const ws = await apiRequest(opts.url, sessionId, '/api/v1/workspaces/register-local', {
    method: 'POST',
    body: JSON.stringify({ path: opts.dir }),
  });

  if (opts.positionals.length > 0) {
    const requirement = opts.positionals.join(' ');
    console.log(`${c.bold}${c.cyan}CodePilot${c.reset} ${c.dim}→ ${ws.path} (${ws.name})${c.reset}`);
    await executePromptWithClarification(opts, sessionId, ws.name, requirement, null);
    return;
  }

  // Interactive REPL mode (like Claude Code / Codex CLI)
  const folderName = path.basename(ws.path);
  console.log(`${c.bold}${c.cyan}CodePilot CLI${c.reset} ${c.dim}— workspace: ${ws.path}${c.reset}`);
  console.log(`${c.dim}Type a requirement or question about this project. Commands: /status, /login, /logout, /exit${c.reset}\n`);

  const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
  try {
    while (true) {
      let line;
      try {
        line = (await rl.question(`${c.cyan}codepilot [${folderName}]> ${c.reset}`)).trim();
      } catch {
        break;
      }
      if (!line) continue;
      if (line === '/exit' || line === '/quit' || line === 'exit') break;
      if (line === '/status') {
        await cmdStatus(opts, sessionId);
        continue;
      }
      if (line === '/login') {
        await cmdLogin(opts, sessionId);
        continue;
      }
      if (line === '/logout') {
        await cmdLogout(opts, sessionId);
        continue;
      }
      try {
        await executePromptWithClarification(opts, sessionId, ws.name, line, rl);
      } catch (err) {
        console.error(`${c.red}Error: ${err.message}${c.reset}\n`);
      }
    }
  } finally {
    rl.close();
  }
}

main().catch((err) => {
  console.error(`${c.red}Fatal: ${err.message}${c.reset}`);
  process.exit(1);
});
