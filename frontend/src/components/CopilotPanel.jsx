import { useEffect, useRef, useState } from 'react';
import {
  AlertCircle,
  CheckCircle2,
  Circle,
  ExternalLink,
  FileCode2,
  GitPullRequest,
  HelpCircle,
  Loader2,
  RotateCcw,
  Send,
  Sparkles,
  Wrench,
  X,
  XCircle,
} from 'lucide-react';
import { resumePipelineStream, streamPipeline } from '../api.js';
import MarkdownView from './MarkdownView.jsx';

const INITIAL_STEPS = [
  { id: 'validate_workspace', label: 'Validate Workspace' },
  { id: 'validate_requirement', label: 'Validate Requirement' },
];

const EXPLAINER_STEPS = [
  { id: 'explainer_agent', label: 'Explainer Agent' },
];

const SDLC_STEPS = [
  { id: 'pm_agent', label: 'PM Agent' },
  { id: 'architect_agent', label: 'Tech Architect' },
  { id: 'developer_agent', label: 'Developer Agent' },
  { id: 'tester_agent', label: 'Tester & Coverage' },
  { id: 'create_pr', label: 'Create Pull Request' },
];

function makeSteps(defs) {
  return defs.map((step) => ({
    ...step,
    status: 'pending', // pending | running | done | warn | retry | error | skipped
    message: '',
    durationMs: null,
    summary: '',
    clarificationQuestions: [],
    tools: [],
  }));
}

function appendUniqueSteps(existing, defs) {
  const seen = new Set(existing.map((s) => s.id));
  const additions = defs.filter((d) => !seen.has(d.id));
  return additions.length > 0 ? [...existing, ...makeSteps(additions)] : existing;
}

function statusClass(status) {
  if (status === 'COMPLETED') return 'ok';
  if (status === 'EXPLAINED') return 'info';
  if (status === 'NEEDS_CLARIFICATION') return 'warn';
  return 'err';
}

function formatDuration(ms) {
  if (ms == null) return '';
  if (ms < 1000) return `${ms}ms`;
  return `${(ms / 1000).toFixed(1)}s`;
}

function StepIcon({ status }) {
  if (status === 'running') return <Loader2 size={13} className="spin step-ico running" />;
  if (status === 'done') return <CheckCircle2 size={13} className="step-ico ok" />;
  if (status === 'warn') return <AlertCircle size={13} className="step-ico warn" />;
  if (status === 'retry') return <RotateCcw size={13} className="step-ico warn" />;
  if (status === 'error') return <XCircle size={13} className="step-ico err" />;
  return <Circle size={11} className="step-ico pending" />;
}

function VerificationCard({ report }) {
  if (!report) return null;
  const buildOk = report.buildAttempted && report.buildSucceeded;
  const testsOk = report.testsAttempted && report.testsSucceeded;

  return (
    <div className="verify-card">
      <div className="verify-title">Verification Report</div>
      <div className="verify-grid">
        <div className={`verify-pill ${report.buildAttempted ? (buildOk ? 'ok' : 'err') : 'muted'}`}>
          {report.buildAttempted ? (buildOk ? <CheckCircle2 size={12} /> : <XCircle size={12} />) : <AlertCircle size={12} />}
          <span>Build: {report.buildAttempted ? (buildOk ? 'PASS' : `FAIL (${report.buildErrorCount})`) : 'SKIPPED'}</span>
        </div>
        <div className={`verify-pill ${report.testsAttempted ? (testsOk ? 'ok' : 'err') : 'muted'}`}>
          {report.testsAttempted ? (testsOk ? <CheckCircle2 size={12} /> : <XCircle size={12} />) : <AlertCircle size={12} />}
          <span>
            Tests: {report.testsAttempted ? `${report.passedTests}/${report.totalTests} passed` : 'SKIPPED'}
          </span>
        </div>
      </div>
      {report.buildErrors?.length > 0 && (
        <ul className="verify-errors">
          {report.buildErrors.slice(0, 5).map((err, idx) => (
            <li key={idx}>{err}</li>
          ))}
        </ul>
      )}
      {report.failedTestDetails?.length > 0 && (
        <ul className="verify-errors">
          {report.failedTestDetails.slice(0, 5).map((err, idx) => (
            <li key={idx}>{err}</li>
          ))}
        </ul>
      )}
      {report.executedTools?.length > 0 && (
        <div className="verify-meta">Tools run: {report.executedTools.length}</div>
      )}
    </div>
  );
}

function LiveRunCard({ msg, now, onOpenFile }) {
  const res = msg.result;
  const elapsedMs = msg.active ? Math.max(0, now - msg.startedAt) : (msg.finishedAt - msg.startedAt);
  const tester = res?.testerResponse;
  const touchedFiles = res
    ? [
        ...(res.developerResponse?.files || []),
        ...(res.developerResponse?.testFiles || []),
        ...(tester?.addedOrUpdatedTestFiles || []),
      ]
    : [];
  const uniquePaths = [];
  const seenPaths = new Set();
  for (const file of touchedFiles) {
    if (file?.path && !seenPaths.has(file.path)) {
      seenPaths.add(file.path);
      uniquePaths.push(file.path);
    }
  }
  const activeReport = tester?.testExecutionReport || res?.developerResponse?.verificationReport;

  return (
    <div className="chat-msg assistant">
      <div className="msg-top space-between">
        <div className="flex-row">
          {msg.active ? (
            <span className="status-pill running">
              <Loader2 size={10} className="spin" />
              <span>{msg.liveLabel || 'STARTING'}</span>
            </span>
          ) : res ? (
            <span className={`status-pill ${statusClass(res.pipelineStatus)}`}>
              {res.pipelineStatus}
            </span>
          ) : (
            <span className="status-pill err">ERROR</span>
          )}
          {res?.fixAttempts > 0 && (
            <span className="retry-pill">{res.fixAttempts} retry</span>
          )}
        </div>
        <span className="elapsed-timer">{formatDuration(elapsedMs)}</span>
      </div>

      <div className="stepper">
        {msg.steps.map((step) => {
          const recentTools = step.tools.slice(-6);
          return (
            <div key={step.id} className={`step-item ${step.status}`}>
              <div className="step-row">
                <StepIcon status={step.status} />
                <span className="step-label">{step.label}</span>
                {step.durationMs != null && (
                  <span className="step-duration">{formatDuration(step.durationMs)}</span>
                )}
              </div>

              {step.status === 'running' && step.message && (
                <div className="step-message">{step.message}</div>
              )}

              {step.summary && (
                <div className="step-summary">{step.summary}</div>
              )}

              {step.clarificationQuestions?.length > 0 && (
                <ul className="clarify-list">
                  {step.clarificationQuestions.map((q, idx) => (
                    <li key={idx}>{q}</li>
                  ))}
                </ul>
              )}

              {recentTools.length > 0 && (
                <div className="tool-feed">
                  {step.tools.length > recentTools.length && (
                    <div className="tool-more">
                      +{step.tools.length - recentTools.length} earlier tool calls
                    </div>
                  )}
                  {recentTools.map((t, idx) => (
                    <div key={`${t.tool}-${idx}`} className="tool-entry">
                      <Wrench size={10} className="tool-ico" />
                      <span className="tool-name">{t.tool}</span>
                      {t.detail && <span className="tool-detail">{t.detail}</span>}
                    </div>
                  ))}
                </div>
              )}
            </div>
          );
        })}
      </div>

      {msg.errorText && <div className="stop-reason error">{msg.errorText}</div>}

      {res?.explainerResponse && (
        <div className="explainer-card">
          <div className="explainer-title">{res.explainerResponse.title}</div>
          <MarkdownView content={res.explainerResponse.answer} />
          {res.explainerResponse.keyFiles?.length > 0 && (
            <div className="section-block">
              <div className="section-title">Key Files ({res.explainerResponse.keyFiles.length})</div>
              <div className="touched-files">
                {res.explainerResponse.keyFiles.map((filePath) => (
                  <button
                    key={filePath}
                    type="button"
                    className="touched-file-btn"
                    onClick={() => onOpenFile(filePath)}
                    title={`Open ${filePath}`}
                  >
                    <FileCode2 size={12} />
                    <span>{filePath}</span>
                  </button>
                ))}
              </div>
            </div>
          )}
          {res.explainerResponse.followUpQuestions?.length > 0 && (
            <div className="section-block">
              <div className="section-title">Follow-up ideas</div>
              <ul className="clarify-list">
                {res.explainerResponse.followUpQuestions.map((q, idx) => (
                  <li key={idx}>{q}</li>
                ))}
              </ul>
            </div>
          )}
        </div>
      )}

      {uniquePaths.length > 0 && (
        <div className="section-block">
          <div className="section-title">Modified &amp; Test Files ({uniquePaths.length})</div>
          <div className="touched-files">
            {uniquePaths.map((filePath) => (
              <button
                key={filePath}
                type="button"
                className="touched-file-btn"
                onClick={() => onOpenFile(filePath)}
                title={`Open ${filePath}`}
              >
                <FileCode2 size={12} />
                <span>{filePath}</span>
              </button>
            ))}
          </div>
        </div>
      )}

      {tester && (
        <div className="section-block">
          <div className="section-title">
            QA Coverage · {tester.independentTestCases?.length || 0} independent cases
            {tester.addedOrUpdatedTestFiles?.length > 0
              ? ` · ${tester.addedOrUpdatedTestFiles.length} test file(s) added`
              : ''}
          </div>
          {tester.missingCoverageIdentified?.length > 0 && (
            <ul className="clarify-list">
              {tester.missingCoverageIdentified.slice(0, 5).map((gap, idx) => (
                <li key={idx}>{gap}</li>
              ))}
            </ul>
          )}
          {tester.failureReports?.length > 0 && (
            <ul className="verify-errors">
              {tester.failureReports.slice(0, 5).map((f, idx) => (
                <li key={idx}>
                  <strong>{f.testName}</strong> ({f.suspectedLocation}): {f.rootCause}
                </li>
              ))}
            </ul>
          )}
        </div>
      )}

      <VerificationCard report={activeReport} />

      {res?.prResult && (
        <div className={`pr-card ${res.prResult.created ? 'ok' : res.prResult.status === 'SKIPPED' ? 'warn' : 'err'}`}>
          <div className="pr-header">
            <GitPullRequest size={13} />
            <span>
              {res.prResult.created
                ? `Pull Request #${res.prResult.prNumber}`
                : `Pull Request (${res.prResult.status})`}
            </span>
          </div>
          {res.prResult.branchName && (
            <div className="pr-branch">
              {res.prResult.branchName} → {res.prResult.baseBranch || 'main'}
            </div>
          )}
          {res.prResult.created && res.prResult.prUrl ? (
            <a
              className="pr-link"
              href={res.prResult.prUrl}
              target="_blank"
              rel="noreferrer"
            >
              <span>{res.prResult.title || res.prResult.prUrl}</span>
              <ExternalLink size={12} />
            </a>
          ) : (
            <div className="pr-msg">{res.prResult.message}</div>
          )}
        </div>
      )}

      {res?.pipelineStatus === 'NEEDS_CLARIFICATION' && res.clarificationQuestions?.length > 0 && (
        <div className="clarify-box">
          <div className="clarify-box-title">
            <HelpCircle size={13} />
            <span>
              {res.clarificationSource === 'ARCHITECT' ? 'Tech Architect' : 'PM Agent'} needs clarification
            </span>
          </div>
          <ol className="clarify-numbered">
            {res.clarificationQuestions.map((q, idx) => (
              <li key={idx}>{q}</li>
            ))}
          </ol>
          <div className="clarify-hint">
            Reply below with only the requested details — the pipeline will resume automatically.
          </div>
        </div>
      )}

      {res?.stopReason && res.pipelineStatus !== 'NEEDS_CLARIFICATION' && (
        <div className="stop-reason">{res.stopReason}</div>
      )}
    </div>
  );
}

export default function CopilotPanel({ workspaceId, onPipelineComplete, onFileChanged, onOpenFile }) {
  const [messages, setMessages] = useState([]);
  const [requirement, setRequirement] = useState('');
  const [maxFixAttempts, setMaxFixAttempts] = useState(1);
  const [running, setRunning] = useState(false);
  const [pendingClarification, setPendingClarification] = useState(null);
  const [now, setNow] = useState(() => Date.now());
  const endRef = useRef(null);

  useEffect(() => {
    if (!running) return undefined;
    const timer = setInterval(() => setNow(Date.now()), 100);
    return () => clearInterval(timer);
  }, [running]);

  useEffect(() => {
    endRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages]);

  const updateRunMessage = (runMsgId, updater) => {
    setMessages((prev) =>
      prev.map((m) => (m.id === runMsgId ? updater(m) : m))
    );
  };

  const applyEvent = (runMsgId, event) => {
    const type = event.type;
    const node = event.node;
    const data = event.data || {};

    if (type === 'pipeline_started') {
      updateRunMessage(runMsgId, (m) => ({
        ...m,
        liveLabel: 'RUNNING',
      }));
      return;
    }

    if (type === 'node_started') {
      updateRunMessage(runMsgId, (m) => {
        let nextSteps = m.steps;
        if (!nextSteps.some((s) => s.id === node)) {
          if (node === 'explainer_agent') {
            nextSteps = appendUniqueSteps(nextSteps, EXPLAINER_STEPS);
          } else if (SDLC_STEPS.some((s) => s.id === node)) {
            nextSteps = appendUniqueSteps(nextSteps, SDLC_STEPS);
          } else {
            nextSteps = appendUniqueSteps(nextSteps, [
              { id: node, label: node.replace(/_/g, ' ') },
            ]);
          }
        }
        return {
          ...m,
          liveLabel: node === 'developer_agent' && data.retry
            ? `RETRY #${data.attempt}`
            : node.replace(/_/g, ' ').toUpperCase(),
          steps: nextSteps.map((s) =>
            s.id === node
              ? { ...s, status: 'running', message: event.message || '' }
              : s
          ),
        };
      });
      return;
    }

    if (type === 'tool_call') {
      updateRunMessage(runMsgId, (m) => ({
        ...m,
        steps: m.steps.map((s) =>
          s.id === node
            ? {
                ...s,
                status: s.status === 'pending' ? 'running' : s.status,
                tools: [...s.tools, { tool: data.tool || 'tool', detail: data.detail || '' }],
              }
            : s
        ),
      }));
      return;
    }

    if (type === 'file_changed') {
      onFileChanged?.(data.path, data.action);
      return;
    }

    if (type === 'node_completed') {
      const nodeStatus = data.status;
      const uiStatus = nodeStatus === 'NEEDS_CLARIFICATION' || nodeStatus === 'SKIPPED'
        ? 'warn'
        : nodeStatus === 'BLOCKED' || nodeStatus === 'FAILED_VERIFICATION' || nodeStatus === 'FAILED' || nodeStatus === 'REJECTED'
          ? 'error'
          : 'done';
      updateRunMessage(runMsgId, (m) => {
        let nextSteps = m.steps.map((s) =>
          s.id === node
            ? {
                ...s,
                status: uiStatus,
                durationMs: data.durationMs ?? s.durationMs,
                message: '',
                summary: data.summary || (node === 'validate_workspace' ? 'Workspace verified.' : s.summary),
                clarificationQuestions: data.clarificationQuestions || [],
              }
            : s
        );
        // Only reveal downstream agents once validate_requirement confirms the route.
        if (node === 'validate_requirement') {
          if (data.route === 'explain') {
            nextSteps = appendUniqueSteps(nextSteps, EXPLAINER_STEPS);
          } else if (data.route === 'allow') {
            nextSteps = appendUniqueSteps(nextSteps, SDLC_STEPS);
          }
        }
        return { ...m, steps: nextSteps };
      });
      return;
    }

    if (type === 'retry') {
      updateRunMessage(runMsgId, (m) => ({
        ...m,
        liveLabel: 'RETRYING',
        steps: m.steps.map((s) =>
          s.id === node
            ? {
                ...s,
                status: 'retry',
                durationMs: data.durationMs ?? s.durationMs,
                message: event.message || 'Retrying...',
              }
            : s
        ),
      }));
      return;
    }

    if (type === 'pipeline_completed') {
      const finalResponse = data.response;
      updateRunMessage(runMsgId, (m) => ({
        ...m,
        active: false,
        finishedAt: Date.now(),
        result: finalResponse,
        steps: m.steps.map((s) =>
          s.status === 'pending' ? { ...s, status: 'skipped' } : s
        ),
      }));
      if (
        finalResponse?.pipelineStatus === 'NEEDS_CLARIFICATION' &&
        finalResponse.runId
      ) {
        setPendingClarification({
          runId: finalResponse.runId,
          source: finalResponse.clarificationSource || 'PM',
          questions: finalResponse.clarificationQuestions || [],
        });
      } else {
        setPendingClarification(null);
      }
      onPipelineComplete?.(finalResponse);
      return;
    }

    if (type === 'pipeline_error') {
      updateRunMessage(runMsgId, (m) => ({
        ...m,
        active: false,
        finishedAt: Date.now(),
        errorText: event.message || 'Pipeline execution failed.',
        steps: m.steps.map((s) => (s.status === 'running' ? { ...s, status: 'error' } : s)),
      }));
    }
  };

  const handleSend = async (e) => {
    e?.preventDefault();
    const trimmed = requirement.trim();
    if (!trimmed || running) return;

    const nowTs = Date.now();
    const userMsgId = nowTs;
    const runMsgId = nowTs + 1;

    const isResuming = Boolean(pendingClarification);
    const activeClarification = pendingClarification;

    // Immediately show both user prompt and live stepper card (0ms perceived latency).
    setNow(nowTs);
    setMessages((prev) => [
      ...prev,
      {
        id: userMsgId,
        role: 'user',
        label: isResuming
          ? `Clarification for ${activeClarification.source === 'ARCHITECT' ? 'Tech Architect' : 'PM Agent'}`
          : 'You',
        text: trimmed,
      },
      {
        id: runMsgId,
        role: 'run',
        active: true,
        startedAt: nowTs,
        finishedAt: null,
        liveLabel: isResuming ? 'RESUMING' : 'CONNECTING',
        steps: isResuming
          ? makeSteps(
              activeClarification.source === 'ARCHITECT'
                ? SDLC_STEPS.slice(1)
                : SDLC_STEPS
            )
          : makeSteps(INITIAL_STEPS),
        result: null,
        errorText: '',
      },
    ]);
    setRequirement('');
    setRunning(true);

    try {
      if (isResuming) {
        await resumePipelineStream(
          { runId: activeClarification.runId, answer: trimmed },
          (event) => applyEvent(runMsgId, event)
        );
      } else {
        await streamPipeline(
          {
            workspaceId,
            requirement: trimmed,
            maxFixAttempts: Number(maxFixAttempts),
          },
          (event) => applyEvent(runMsgId, event)
        );
      }
    } catch (err) {
      updateRunMessage(runMsgId, (m) => ({
        ...m,
        active: false,
        finishedAt: Date.now(),
        errorText: err.message || 'Pipeline stream failed.',
        steps: m.steps.map((s) => (s.status === 'running' ? { ...s, status: 'error' } : s)),
      }));
    } finally {
      setRunning(false);
    }
  };

  const handleKeyDown = (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') {
      e.preventDefault();
      handleSend();
    }
  };

  return (
    <aside className="copilot-pane">
      <div className="pane-header">
        <div className="flex-row">
          <Sparkles size={14} className="brand-icon" />
          <span>CODEPILOT COPILOT</span>
        </div>
        <span className="copilot-badge">Live SSE</span>
      </div>

      <div className="copilot-messages">
        {messages.length === 0 && (
          <div className="copilot-welcome">
            <Sparkles size={22} className="brand-icon" />
            <p>
              Describe what you want to build or change in <strong>{workspaceId}</strong>.
            </p>
            <p className="muted">
              Watch every LangGraph step, tool call, build, and test run live in real time.
            </p>
          </div>
        )}

        {messages.map((msg) => {
          if (msg.role === 'user') {
            return (
              <div key={msg.id} className="chat-msg user">
                <div className="msg-label">{msg.label || 'You'}</div>
                <div className="msg-body">{msg.text}</div>
              </div>
            );
          }
          return <LiveRunCard key={msg.id} msg={msg} now={now} onOpenFile={onOpenFile} />;
        })}
        <div ref={endRef} />
      </div>

      <form
        className={`copilot-composer ${pendingClarification ? 'clarify-mode' : ''}`}
        onSubmit={handleSend}
      >
        {pendingClarification && (
          <div className="composer-clarify-banner">
            <div className="flex-row">
              <HelpCircle size={12} />
              <span>
                Answering {pendingClarification.source === 'ARCHITECT' ? 'Tech Architect' : 'PM Agent'}
              </span>
            </div>
            <button
              type="button"
              className="clarify-cancel-btn"
              onClick={() => setPendingClarification(null)}
              title="Start a new requirement instead"
              disabled={running}
            >
              <X size={12} />
              <span>Cancel</span>
            </button>
          </div>
        )}
        <textarea
          rows={3}
          placeholder={
            pendingClarification
              ? 'Provide only the clarification requested above... (Ctrl+Enter to resume)'
              : 'Ask CodePilot to implement a feature... (Ctrl+Enter to send)'
          }
          value={requirement}
          onChange={(e) => setRequirement(e.target.value)}
          onKeyDown={handleKeyDown}
          disabled={running}
        />
        <div className="composer-actions">
          {pendingClarification ? (
            <span className="clarify-mode-note">Resumes current run</span>
          ) : (
            <label className="retries-control" title="Max Developer verification retries">
              <span>Retries</span>
              <select
                value={maxFixAttempts}
                onChange={(e) => setMaxFixAttempts(Number(e.target.value))}
                disabled={running}
              >
                <option value={0}>0</option>
                <option value={1}>1</option>
                <option value={2}>2</option>
                <option value={3}>3</option>
              </select>
            </label>
          )}
          <button
            type="submit"
            className="send-btn"
            disabled={running || !requirement.trim()}
            title={pendingClarification ? 'Send clarification and resume' : 'Send requirement'}
          >
            <Send size={14} />
            <span>{running ? 'Running...' : pendingClarification ? 'Resume' : 'Send'}</span>
          </button>
        </div>
      </form>
    </aside>
  );
}
