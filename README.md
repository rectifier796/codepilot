# CodePilot

**CodePilot** is an AI-powered software delivery IDE that connects to your GitHub account via **zero-secret OAuth Device Flow** (just like `gh auth login` and VS Code), clones repositories and branches into isolated local workspaces, and runs a LangGraph4j-orchestrated multi-agent pipeline to take a plain-English feature request all the way from **requirements → architecture → code → independent tests → GitHub Pull Request**.

It pairs a **Spring Boot 4 / Java 21 / Spring AI / LangGraph4j** backend with a **VS Code–style React (Vite)** frontend that streams every pipeline step, tool call, clarification prompt, and file update in real time over Server-Sent Events (SSE).

---

## Table of Contents

- [Screenshots](#screenshots)
- [Key Features](#key-features)
- [Architecture & Pipeline](#architecture--pipeline)
- [Agent Tool Isolation](#agent-tool-isolation)
- [Tech Stack](#tech-stack)
- [Project Structure](#project-structure)
- [Prerequisites](#prerequisites)
- [Setup Guide](#setup-guide)
  - [1. Clone the Repository](#1-clone-the-repository)
  - [2. Add Your OpenAI Key Locally](#2-add-your-openai-key-locally)
  - [3. Start the Backend](#3-start-the-backend)
  - [4. Choose How to Use CodePilot](#4-choose-how-to-use-codepilot-web-ide-or-terminal-cli)
- [How to Use CodePilot](#how-to-use-codepilot)
- [API Reference](#api-reference)
- [Security Model](#security-model)
- [Testing & Building](#testing--building)
- [Troubleshooting](#troubleshooting)

---

## Screenshots

### 1. Connect with GitHub
![CodePilot Connect with GitHub screen](img/image0.png)

### 2. Create & Manage Workspaces
![CodePilot Workspaces page](img/image1.png)

### 3. VS Code–Style IDE with Live SSE Pipeline
![CodePilot IDE running PM Agent over live SSE](img/image2.png)

### 4. Independent Tester & Coverage Agent with Live Tool Calls
![CodePilot IDE showing Tester Agent tool calls and newly generated files](img/image3.png)

### 5. Intent Gate & Read-Only Explainer Agent (`EXPLAINED`)
![CodePilot IDE showing Validate Requirement routing a project question directly to the Explainer Agent](img/image4.png)

---

## Key Features

- **Zero-Secret GitHub Authentication (No PATs, No Private Keys, No Database)**
  - Uses **GitHub OAuth Device Flow** with a public client ID (`Ov23liP0Pv2VZwpTcTiQ`) out of the box — anyone who clones the repo just sets `OPENAI_API_KEY`, clicks **Connect with GitHub**, and approves the one-time 8-character code on GitHub.
  - Tokens live **strictly in backend JVM memory** and are cleared on **Disconnect** or server restart.
  - Non-secret workspace ownership metadata is persisted locally in `data/github-app-state.json` — no database required.
  - Also supports an optional full **GitHub App** mode (`RS256` JWT + 1-hour installation access tokens) for shared team servers.
- **Isolated Workspaces with Branch Selection**
  - Each workspace lives under the configurable root `workspace/` directory.
  - Create a workspace by entering a name, choosing a GitHub repository from the dropdown, and selecting the **target branch** (or leave blank for an empty workspace).
  - Automated Pull Requests target the exact branch you selected when creating the workspace.
  - Cloned repositories use a one-shot Git HTTP auth header so tokens are never saved in `.git/config`.
- **3-Layer Requirement Gate & Read-Only Explainer Agent**
  - **Validate Requirement (`validate_requirement`):**
    1. *Layer 1 (zero-cost deterministic):* blocks empty, too-short, oversized, spam, greetings, and prompt-injection inputs before touching any LLM.
    2. *Layer 2 (lightweight zero-tool LLM classifier):* classifies input as a real SDLC requirement (`allow`), a codebase explanation question (`explain`), or off-topic/unsafe (`reject`).
    3. *Layer 3 (PM Agent backup guardrail):* if an off-topic request ever slips through, PM skips all tools and returns `REJECTED`.
  - **Explainer Agent (`explainer_agent`):** answers questions about your workspace project (*"How does AddController work?"*, *"What endpoints are exposed here?"*) strictly **read-only** without entering the SDLC pipeline. Renders detailed GitHub-flavored Markdown with syntax-highlighted code blocks, tables, and clickable **Key Files** links that open straight in the editor.
- **LangGraph4j Multi-Agent Orchestration**
  - **PM Agent** inspects the codebase and refines your request into structured functional requirements, acceptance criteria, and edge cases.
  - **Tech Architect Agent** inspects the codebase and produces the component design, API contracts, data models, implementation plan, and testing strategy.
  - **Developer Agent** implements the design directly inside the workspace, runs builds/tests/static analysis, and returns a host-verified `VerificationReport`.
  - **Tester Agent** independently designs test cases from PM & Architect outputs (without relying on the Developer's raw test files), fills coverage gaps, executes the full test suite, and routes structured failure reports back to the Developer Agent up to the configured retry limit.
  - **PR Management Service** *(deterministic, not an AI agent)* creates a feature branch (`codepilot/<feature>-<id>`), commits and pushes verified changes, asks the LLM to draft a PR title/description, and opens a GitHub Pull Request. It **never** pushes to `main`/`master`, **never** creates a PR when tests fail, and **never** auto-merges.
- **Interactive Clarification Loops**
  - If the PM Agent or Tech Architect Agent needs missing details, the pipeline pauses and asks clear questions right in the Copilot panel, then resumes from that exact step with your answer.
  - If the Architect detects a requirements gap, it can autonomously route clarification back to the PM Agent.
- **Self-Correcting Output Validation**
  - `LlmValidationRetry` catches malformed JSON or invalid structured agent outputs and internally prompts the LLM to fix them (up to 2 retries) before surfacing errors.
- **VS Code–Style React IDE**
  - File explorer with refresh, multi-tab code editor with **VS Code Dark+** syntax highlighting (`highlight.js`) and wheel-scrollable hidden-scrollbar tabs, inline save, and a live SSE Copilot panel.

---

## Architecture & Pipeline

```mermaid
flowchart LR
    U["User (Browser)"] --> L["Login with GitHub"]
    L --> W["Select / Create Workspace"]
    W --> V["validate_workspace"]
    V --> G["validate_requirement (3-Layer Gate)"]
    G -- "OFF_TOPIC / UNSAFE" --> REJ["END (REJECTED)"]
    G -- "PROJECT_QUESTION" --> EXP["explainer_agent (Read-Only)"]
    EXP --> DONE_E["END (EXPLAINED)"]
    G -- "VALID / NEEDS_CLARIFICATION" --> PM["pm_agent"]
    PM -- "REJECTED (Backup Guardrail)" --> REJ
    PM -- "Needs User Clarification" --> U
    PM -- "READY" --> AR["architect_agent"]
    AR -- "Clarification -> PM" --> PM
    AR -- "Clarification -> User" --> U
    AR -- "READY" --> DEV["developer_agent"]
    DEV --> TST["tester_agent"]
    TST -- "Tests Failed & Retries Left" --> DEV
    TST -- "All Tests Passed" --> PR["create_pr (PR Management Service)"]
    PR --> GH["GitHub Pull Request URL"]
```

---

## Agent Tool Isolation

CodePilot enforces strict least-privilege access across all 18 workspace-scoped Spring AI `@Tool` methods:

| Tool Group | Tools | Explainer | PM | Architect | Developer | Tester |
| --- | --- | :---: | :---: | :---: | :---: | :---: |
| **Read-only Repository** (`WorkspaceRepositoryTools`) | `get_repository_structure`, `search_code`, `read_file`, `find_symbol`, `get_file_dependencies`, `search_references` | Yes | Yes | Yes | Yes | Yes |
| **Workspace Write** (`WorkspaceWriteTools`) | `create_file`, `update_file`, `delete_file`, `apply_patch`, `move_file`, `get_git_diff` | No | No | No | Yes | Yes |
| **Build & Verification** (`WorkspaceVerificationTools`) | `run_build`, `run_tests`, `run_specific_test`, `get_build_logs`, `get_test_results`, `run_static_analysis` | No | No | No | Yes | Yes |

All tools validate paths strictly against the target `workspaceId` directory (blocking path traversal and symlinks). GitHub authentication and Pull Request operations remain strictly outside all AI agent tools and prompts.

---

## Tech Stack

- **Backend:** Java 21, Spring Boot 4.2.0, Spring AI 2.1.0 (OpenAI Responses API), LangGraph4j 1.9.15, Spring Boot OpenTelemetry + Langfuse OTLP, Maven Wrapper (`mvnw` / `mvnw.cmd`)
- **Frontend:** React 19, Vite 6, `lucide-react`, `highlight.js`
- **Git & VCS:** Local `git` CLI + GitHub App REST API

---

## Project Structure

```text
CodePilot/
├── src/main/java/com/codepilot/
│   ├── config/          # CORS configuration
│   ├── controller/      # REST & SSE controllers (GitHub App, Workspaces, Pipeline, Agents)
│   ├── exception/       # Domain exceptions & GlobalExceptionHandler
│   ├── github/          # GitHub App properties, RS256 JWT, token cache, JSON store, auth service
│   ├── graph/           # LangGraph4j pipeline state, SSE event bus, orchestration service
│   ├── model/           # Request/response records & enums
│   ├── observability/   # Langfuse OpenTelemetry OTLP exporter & agent observation helpers
│   ├── service/         # Gate, Explainer, PM, Architect, Developer, Tester, Workspace, PR, Retry
│   ├── tools/           # Workspace-scoped Spring AI @Tool implementations
│   └── validator/       # Structured response validators
├── src/main/resources/
│   ├── application.properties
│   ├── application-local.properties   # (gitignored — put your secrets here)
│   └── prompts/                       # System prompts for Gate, Explainer, PM, Architect, Dev, Tester
├── src/test/java/com/codepilot/       # Unit & WebMvcTest suite
├── frontend/
│   ├── src/pages/       # LoginPage, WorkspacesPage, IdePage
│   ├── src/components/  # FileTree, CodeEditor, CopilotPanel, MarkdownView
│   ├── src/api.js       # REST + SSE client
│   └── vite.config.js   # Proxies /api -> http://localhost:8080
├── cli/                 # Zero-dependency Node terminal CLI (`codepilot`)
├── packaging/           # Windows standalone packager (jpackage + Node SEA)
├── workspace/           # (gitignored) Isolated cloned/blank user workspaces
└── data/                # (gitignored) Non-secret GitHub App state JSON
```

---

## Prerequisites

- **Java 21+** (JDK)
- **Node.js 18+** and **npm**
- **Git** installed and available on `PATH`
- An **OpenAI API key**
- A **GitHub account** *(no PAT or GitHub App setup required!)*

---

## Setup Guide

### 1. Clone the Repository

```bash
git clone https://github.com/rectifier796/codepilot.git
cd codepilot
```

### 2. Add Your OpenAI Key Locally

Create **`src/main/resources/application-local.properties`** (already gitignored):

```properties
spring.ai.openai.api-key=YOUR_OPENAI_API_KEY
spring.ai.openai.responses.model=gpt-5.4
```

**That's it — no GitHub token, client secret, or private key is required.** CodePilot uses **GitHub OAuth Device Flow** with a public client ID (`Ov23liP0Pv2VZwpTcTiQ`) out of the box (the same zero-secret login model as `gh auth login` and VS Code).

<details>
<summary><strong>Optional / Advanced: Use your own GitHub OAuth App or GitHub App</strong></summary>

To override the default public Device Flow client ID, set `GITHUB_DEVICE_CLIENT_ID` (or `codepilot.github.device-client-id`) to your own OAuth App/GitHub App client ID with **Enable Device Flow** checked on GitHub.

For shared team servers that prefer a full **GitHub App** (`RS256` JWT + 1-hour installation access tokens), configure:

| Environment Variable | Property | Default |
| --- | --- | --- |
| `GITHUB_APP_ID` | `codepilot.github.app-id` | *(optional)* |
| `GITHUB_APP_SLUG` | `codepilot.github.app-slug` | *(optional)* |
| `GITHUB_APP_PRIVATE_KEY_PATH` | `codepilot.github.private-key-path` | *(or `GITHUB_APP_PRIVATE_KEY`)* |
| `GITHUB_APP_CLIENT_ID` | `codepilot.github.oauth-client-id` | *(optional)* |
| `GITHUB_APP_CLIENT_SECRET` | `codepilot.github.oauth-client-secret` | *(optional)* |

Required GitHub App permissions: **Contents** (`Read and write`), **Pull requests** (`Read and write`), **Metadata** (`Read-only`). Callback URL: `http://localhost:8080/api/v1/github/callback`.

</details>

Other optional settings:

| Environment Variable | Property | Default |
| --- | --- | --- |
| `OPENAI_API_KEY` | `spring.ai.openai.api-key` | *(required)* |
| `CODEPILOT_GATE_ENABLED` | `codepilot.gate.enabled` | `true` |
| `CODEPILOT_GATE_MODEL` | `codepilot.gate.model` | *(uses default model; e.g. set `gpt-4o-mini` / `gpt-4.1-mini`)* |
| `LANGFUSE_ENABLED` | `codepilot.langfuse.enabled` | `true` *(exports only when keys are set)* |
| `LANGFUSE_BASE_URL` | `codepilot.langfuse.base-url` | `https://cloud.langfuse.com` *(use `https://us.cloud.langfuse.com` for US or `http://localhost:3000` for self-hosted)* |
| `LANGFUSE_PUBLIC_KEY` | `codepilot.langfuse.public-key` | *(optional — `pk-lf-...`)* |
| `LANGFUSE_SECRET_KEY` | `codepilot.langfuse.secret-key` | *(optional — `sk-lf-...`)* |
| `CODEPILOT_WORKSPACE_DIR` | `codepilot.workspace.root-dir` | `workspace` |
| `CODEPILOT_PR_ENABLED` | `codepilot.github.enabled` | `true` |
| `CODEPILOT_PR_BASE_BRANCH` | `codepilot.github.base-branch` | auto-detected (`main`) |
| `CODEPILOT_FRONTEND_URL` | `codepilot.github.frontend-redirect-url` | `http://localhost:5173` |
| `CODEPILOT_GITHUB_STATE_FILE` | `codepilot.github.state-file-path` | `data/github-app-state.json` |

### 3. Start the Backend

On **Windows (PowerShell)**:

```powershell
.\mvnw.cmd spring-boot:run
```

On **macOS / Linux**:

```bash
./mvnw spring-boot:run
```

The Spring Boot API starts on **`http://localhost:8080`**.

### 4. Choose How to Use CodePilot (Web IDE **or** Terminal CLI)

#### Option A — Web IDE (Browser)

Open a second terminal:

```bash
cd frontend
npm install
npm run dev
```

The React IDE starts on **`http://localhost:5173`** (Vite proxies `/api` requests directly to `http://localhost:8080`).

#### Option B — Terminal CLI (`codepilot` in VS Code / PowerShell / bash)

Zero extra npm dependencies (requires **Node.js 18+**):

```bash
cd cli
npm link
```

Now open **any** project folder in VS Code's integrated terminal (or any shell) and run:

```bash
cd /path/to/your-project
codepilot config          # one-time: save your OpenAI API key to ~/.codepilot/config.properties
codepilot login           # connect GitHub via zero-secret Device Flow
codepilot                 # start interactive REPL (or pass a prompt in quotes)
```

One-shot & workspace switching commands:

```bash
codepilot "explain how AddController works"
codepilot "add input validation and unit tests for POST /api/add"
codepilot --dir /path/to/another-project     # switch workspace without cd
codepilot --retries 2                        # set max Developer <-> Tester retries
codepilot status                             # show backend, GitHub, and workspace status
codepilot logout                             # disconnect GitHub session
```

> If the backend isn't running yet, `codepilot` auto-starts it and writes server logs to `~/.codepilot/server.log`.

#### Option C — Standalone Windows Executable (`codepilot.exe`, No Java / No Node Needed)

Build a self-contained, secret-free Windows bundle (requires JDK 21+ with `jpackage` and Node.js 24+ on the **build** machine only):

```powershell
powershell -ExecutionPolicy Bypass -File .\packaging\build-windows.ps1
```

This creates **`dist\CodePilot-windows-x64.zip`** containing:
- `codepilot.exe` (Node SEA standalone CLI)
- `server\CodePilotServer.exe` (Spring Boot backend + trimmed Java runtime via `jpackage`; `application-local.properties` is automatically stripped and verified absent)
- `install.bat` (adds the extracted folder to the user's Windows `PATH`)
- `USAGE.txt`

Anyone who receives the ZIP only needs **Git** and their own **OpenAI API key** — extract, double-click `install.bat`, open a new terminal, and run `codepilot config` → `codepilot login` → `codepilot`.

---

## How to Use CodePilot

1. **Sign in with GitHub**
   - Open `http://localhost:5173` and click **Connect with GitHub**.
   - CodePilot displays a one-time **8-character verification code** (auto-copied to your clipboard).
   - Click **Open GitHub to Authorize**, paste the code at `https://github.com/login/device`, and click **Authorize**.
   - CodePilot detects approval automatically and opens **Your Workspaces**.
   - *(Note: When using the default OAuth App, GitHub displays **"Full control of private repositories"** for the `repo` scope — this is GitHub's smallest scope allowing branch pushes and PRs on private repos. CodePilot does not delete repos, change account settings, or persist the token.)*

2. **Create or Open a Workspace**
   - In **Create Workspace**, enter a **Workspace Name**.
   - Choose a repository from the **GitHub Repository** dropdown *(or select **Blank workspace**)*.
   - Once a repository is selected, a **Branch** dropdown loads automatically (defaulting to the repo's default branch). Pick the branch you want to clone and open PRs against.
   - Click **Create & Open Workspace**.
   - All workspaces you create appear under **Your Workspaces** with their repository and branch badges.

3. **Ask Questions or Make Changes in the Copilot Panel**
   - The IDE opens with the **Explorer** on the left, **VS Code–style code editor** in the center, and **CodePilot Copilot** on the right.
   - **Ask about your project** (e.g. *"What endpoints are available?"*, *"Explain how AddController works"*): routed directly to the read-only **Explainer Agent** — skips the SDLC pipeline and returns a detailed, Markdown-formatted answer with syntax-highlighted code blocks, tables, and clickable **Key Files** chips.
   - **Off-topic / spam / unsafe prompts** (e.g. *"what is docker?"*, *"hi"*): blocked immediately at **Validate Requirement** with a helpful example rewrite.
   - **Request a code change** (e.g. *"Add input validation and unit tests for the user registration endpoint"*): runs the full LangGraph4j SDLC pipeline live over SSE:
     1. **Validate Workspace**
     2. **Validate Requirement** (3-layer intent gate)
     3. **PM Agent** requirements refinement (with live tool calls)
     4. **Tech Architect Agent** design blueprint
     5. **Developer Agent** code generation, file writes, build & tests
     6. **Tester Agent** independent tests, coverage checks & auto-retry loop if any test fails
     7. **Create Pull Request** — pushes a new `codepilot/...` feature branch and displays the PR link when all tests pass.
   - If the PM or Architect Agent asks clarifying questions, reply directly in the Copilot input box to resume the exact same run.

4. **Review & Save**
   - Click any file in the Explorer to inspect syntax-highlighted changes, edit manually if needed, and save.
   - Review the opened Pull Request on GitHub and merge when satisfied (CodePilot never auto-merges).

---

## API Reference

### GitHub Auth & User Workspaces (`/api/v1/github`)

| Method | Endpoint | Description |
| --- | --- | --- |
| `GET` | `/status` | Current session GitHub connection status (no secrets/tokens) |
| `POST` | `/device/start` | Starts GitHub OAuth Device Flow and returns the one-time user code |
| `POST` | `/device/poll` | Polls GitHub until the user approves the device login |
| `GET` | `/connect` | *(Optional GitHub App mode)* Generates CSRF-protected authorize URL |
| `GET` | `/callback` | *(Optional GitHub App mode)* Handles OAuth/App installation callback |
| `GET` | `/repositories` | Lists repositories accessible to the connected GitHub account |
| `GET` | `/repositories/{owner}/{repo}/branches` | Lists branches for a selected repository |
| `PUT` | `/repositories/selection` | *(Optional GitHub App mode)* Persists selected repository allowlist |
| `GET` | `/workspaces` | Lists workspaces owned by the connected user |
| `POST` | `/workspaces` | Creates a workspace (`{ workspaceName, repoFullName?, branch? }`) |
| `POST` | `/repositories/{owner}/{repo}/workspace` | Clones a selected repo into an isolated workspace |
| `DELETE` | `/connection` | Disconnects GitHub and evicts all in-memory tokens |

### Workspaces & Files (`/api/v1/workspaces`)

| Method | Endpoint | Description |
| --- | --- | --- |
| `GET` | `/` | Lists all workspace directories under `workspace/` |
| `POST` | `/` | Creates a blank workspace or clones a Git URL |
| `POST` | `/register-local` | Register an existing local folder as a workspace (used by `codepilot` CLI) |
| `GET` | `/{workspaceId}/files` | Returns directory/file structure |
| `GET` | `/{workspaceId}/files/content?path=...` | Reads a file's content |
| `PUT` | `/{workspaceId}/files/content` | Saves updated file content |

### Pipeline (`/api/v1/pipeline`)

| Method | Endpoint | Description |
| --- | --- | --- |
| `POST` | `/run` | Runs the full LangGraph4j pipeline synchronously |
| `POST` | `/stream` | Runs the pipeline with live SSE progress events |
| `POST` | `/resume` | Resumes a paused clarification run synchronously |
| `POST` | `/resume/stream` | Resumes a paused clarification run over SSE |
| `GET` | `/graph` | Returns the LangGraph4j pipeline diagram |

### Individual Agent Endpoints

| Method | Endpoint | Description |
| --- | --- | --- |
| `POST` | `/api/v1/explainer/ask?workspaceId=...` | Ask the standalone read-only Explainer Agent (`{ question }`) |
| `POST` | `/api/v1/pm/refine` | Run PM Agent directly (requires `workspaceId`) |
| `POST` | `/api/v1/architect/design?workspaceId=...` | Run Tech Architect Agent directly |
| `POST` | `/api/v1/developer/implement?workspaceId=...` | Run Developer Agent directly |
| `POST` | `/api/v1/tester/verify?workspaceId=...` | Run Tester Agent directly |

---

## Security Model

- **Zero secrets in the repo:** The default Device Flow uses only a public `client_id` (`Ov23liP0Pv2VZwpTcTiQ`) — no PAT, client secret, or `.pem` private key is required or committed.
- **In-memory tokens only:** Device Flow user tokens and *(optional)* GitHub App installation tokens live **strictly in backend JVM memory**, never in browser storage, cookies, `data/github-app-state.json`, `.git/config`, logs, or LLM prompts, and are evicted immediately on **Disconnect** or server restart.
- **Browser cookies** (`cp_session`) contain only an opaque random UUID (`HttpOnly; SameSite=Lax`).
- **Git clone/push** uses one-shot `-c http.https://github.com/.extraheader=...` headers; credentials are never stored in `.git/config` and are redacted from error messages.
- **Secrets stay out of Git:** `.gitignore` excludes `application-local.properties`, `*.local.properties`, `*.pem`, `.env*`, `data/`, `workspace/`, and build outputs.
- **Safe PR guardrails:** CodePilot never pushes to `main`/`master`, verifies that `origin` matches the bound repository, blocks PR creation if tests fail, opens PRs against the branch you selected, and never merges automatically.
- **Want per-repository fine-grained permissions?** Set `GITHUB_DEVICE_CLIENT_ID` to a **GitHub App** client ID (with **Enable Device Flow** checked and only `Contents: Read and write`, `Pull requests: Read and write`, `Metadata: Read-only`) — still no secret or `.pem` key needed.

---

## Testing & Building

Run backend tests:

```powershell
# Windows
.\mvnw.cmd test

# macOS / Linux
./mvnw test
```

Build the React frontend for production:

```bash
cd frontend
npm run build
```

---

## Troubleshooting

- **`Failed to start GitHub Device Flow. Ensure 'Enable Device Flow' is checked...`**
  - If you overrode `GITHUB_DEVICE_CLIENT_ID` with your own OAuth App or GitHub App, verify **Enable Device Flow** is checked in that app's settings on GitHub.
- **Branch dropdown stays on only `main` or fails to load**
  - Verify your GitHub session is still active (click **Disconnect** and sign in again if the backend restarted — tokens live in memory only).
- **Pull Request creation is skipped**
  - Check that the workspace was created from the **GitHub Repository** dropdown (not blank), tests passed with zero failures/errors, there are uncommitted changes in the workspace, and `codepilot.github.enabled=true`.
- **Target workspace build fails without Maven on `PATH`**
  - `WorkspaceVerificationTools` checks the workspace's own `mvnw` first, then `PATH`, `MAVEN_HOME`/`M2_HOME`, and finally `~/.m2/wrapper/dists/`. Install Maven or include `mvnw` in target projects for best results.
- *(Optional GitHub App mode)* **`Failed to list user GitHub App installations.`**
  - Verify `codepilot.github.oauth-client-id` starts with **`Iv...`** (from your **GitHub App** page), **not** `Ov...` (from a standalone OAuth App), and use forward slashes `/` in Windows `.pem` paths.
