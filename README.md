# CodePilot

**CodePilot** is an AI-powered software delivery IDE that connects to your GitHub account via a **GitHub App**, clones repositories into isolated local workspaces, and runs a LangGraph4j-orchestrated multi-agent pipeline to take a plain-English feature request all the way from **requirements → architecture → code → independent tests → GitHub Pull Request**.

It pairs a **Spring Boot 4 / Java 21 / Spring AI / LangGraph4j** backend with a **VS Code–style React (Vite)** frontend that streams every pipeline step, tool call, clarification prompt, and file update in real time over Server-Sent Events (SSE).

---

## Table of Contents

- [Key Features](#key-features)
- [Architecture & Pipeline](#architecture--pipeline)
- [Agent Tool Isolation](#agent-tool-isolation)
- [Tech Stack](#tech-stack)
- [Project Structure](#project-structure)
- [Prerequisites](#prerequisites)
- [Setup Guide](#setup-guide)
  - [1. Clone the Repository](#1-clone-the-repository)
  - [2. Create & Configure a GitHub App](#2-create--configure-a-github-app)
  - [3. Add Your Credentials Locally](#3-add-your-credentials-locally)
  - [4. Start the Backend](#4-start-the-backend)
  - [5. Start the Frontend](#5-start-the-frontend)
- [How to Use CodePilot](#how-to-use-codepilot)
- [API Reference](#api-reference)
- [Security Model](#security-model)
- [Testing & Building](#testing--building)
- [Troubleshooting](#troubleshooting)

---

## Key Features

- **GitHub App Authentication (No PATs, No Database)**
  - Sign in with GitHub using a proper GitHub App (`RS256` App JWT + short-lived 1-hour installation access tokens).
  - Non-secret session metadata (user↔installation mapping, selected repos, workspace bindings) is persisted locally in `data/github-app-state.json` — no database required.
- **Isolated Workspaces**
  - Each workspace lives under the configurable root `workspace/` directory.
  - Create a workspace by entering a name and choosing a GitHub repository from your dropdown (or leave it blank for an empty workspace).
  - Cloned repositories use a one-shot Git HTTP auth header so tokens are never saved in `.git/config`.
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
    U["User (Browser)"] --> L["Login with GitHub App"]
    L --> W["Select / Create Workspace"]
    W --> V["validate_workspace"]
    V --> PM["pm_agent"]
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

| Tool Group | Tools | PM | Architect | Developer | Tester |
| --- | --- | :---: | :---: | :---: | :---: |
| **Read-only Repository** (`WorkspaceRepositoryTools`) | `get_repository_structure`, `search_code`, `read_file`, `find_symbol`, `get_file_dependencies`, `search_references` | Yes | Yes | Yes | Yes |
| **Workspace Write** (`WorkspaceWriteTools`) | `create_file`, `update_file`, `delete_file`, `apply_patch`, `move_file`, `get_git_diff` | No | No | Yes | Yes |
| **Build & Verification** (`WorkspaceVerificationTools`) | `run_build`, `run_tests`, `run_specific_test`, `get_build_logs`, `get_test_results`, `run_static_analysis` | No | No | Yes | Yes |

All tools validate paths strictly against the target `workspaceId` directory (blocking path traversal and symlinks). GitHub authentication and Pull Request operations remain strictly outside all AI agent tools and prompts.

---

## Tech Stack

- **Backend:** Java 21, Spring Boot 4.2.0, Spring AI 2.1.0 (OpenAI Responses API), LangGraph4j 1.9.15, Maven Wrapper (`mvnw` / `mvnw.cmd`)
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
│   ├── service/         # PM, Architect, Developer, Tester, Workspace, PR Management, Retry
│   ├── tools/           # Workspace-scoped Spring AI @Tool implementations
│   └── validator/       # Structured response validators
├── src/main/resources/
│   ├── application.properties
│   ├── application-local.properties   # (gitignored — put your secrets here)
│   └── prompts/                       # System prompts for PM, Architect, Developer, Tester
├── src/test/java/com/codepilot/       # Unit & WebMvcTest suite
├── frontend/
│   ├── src/pages/       # LoginPage, WorkspacesPage, IdePage
│   ├── src/components/  # FileTree, CodeEditor, CopilotPanel
│   ├── src/api.js       # REST + SSE client
│   └── vite.config.js   # Proxies /api -> http://localhost:8080
├── workspace/           # (gitignored) Isolated cloned/blank user workspaces
└── data/                # (gitignored) Non-secret GitHub App state JSON
```

---

## Prerequisites

- **Java 21+** (JDK)
- **Node.js 18+** and **npm**
- **Git** installed and available on `PATH`
- An **OpenAI API key**
- A **GitHub account** (to register your own GitHub App)

---

## Setup Guide

### 1. Clone the Repository

```bash
git clone https://github.com/rectifier796/codepilot.git
cd codepilot
```

### 2. Create & Configure a GitHub App

> **Important:** Create a **GitHub App** under **Settings → Developer settings → GitHub Apps**, **not** a standalone OAuth App. Standalone OAuth Apps (`Ov23li...`) cannot call `/user/installations`.

Use these settings when creating the app:

- **GitHub App name:** e.g. `CodePilot Local` *(unique name — determines your App Slug)*
- **Homepage URL:** `http://localhost:5173`
- **Redirect URI:** `http://localhost:8080/api/v1/github/callback`
- **Allow wildcard matching:** Unchecked
- **Expire user authorization tokens:** Checked
- **Request user authorization (OAuth) during installation:** **Checked**
- **Enable Device Flow:** Unchecked
- **Redirect on update:** Checked
- **Webhook → Active:** Unchecked
- **Repository permissions:**
  - **Contents:** `Read and write`
  - **Pull requests:** `Read and write`
  - **Metadata:** `Read-only` *(auto-selected)*
  - Leave all other repository, organization, account, and enterprise permissions as `No access`.
- **Where can this GitHub App be installed?**
  - `Only on this account` for personal testing, or `Any account` to allow other users/orgs to connect.

After clicking **Create GitHub App**:

1. Copy the **App ID** (numeric ID at the top of the **General** page).
2. Copy the **App Slug** from the app URL (`https://github.com/apps/<slug>`).
3. Copy the **Client ID** *(starts with `Iv...`)* and click **Generate a new client secret** to get the **Client Secret**.
4. Scroll to **Private keys**, click **Generate a private key** (downloads a `.pem` file), and store it **outside** the repository folder (e.g. `C:/github/codepilot.private-key.pem` or `~/.secrets/codepilot.private-key.pem`).
5. Click **Install App** in the left sidebar to install it on your account and choose which repositories CodePilot may access.

### 3. Add Your Credentials Locally

Create **`src/main/resources/application-local.properties`** (this file is already gitignored):

```properties
# OpenAI (Spring AI)
spring.ai.openai.api-key=YOUR_OPENAI_API_KEY
spring.ai.openai.responses.model=gpt-5.4

# GitHub App (use forward slashes / for Windows file paths)
codepilot.github.app-id=YOUR_GITHUB_APP_ID
codepilot.github.app-slug=YOUR_GITHUB_APP_SLUG
codepilot.github.private-key-path=C:/path/to/your-app.private-key.pem
codepilot.github.oauth-client-id=YOUR_GITHUB_APP_CLIENT_ID
codepilot.github.oauth-client-secret=YOUR_GITHUB_APP_CLIENT_SECRET
```

Alternatively, you can supply the same settings as environment variables:

| Environment Variable | Property | Default |
| --- | --- | --- |
| `OPENAI_API_KEY` | `spring.ai.openai.api-key` | *(required)* |
| `GITHUB_APP_ID` | `codepilot.github.app-id` | *(required for GitHub)* |
| `GITHUB_APP_SLUG` | `codepilot.github.app-slug` | *(required for install redirect)* |
| `GITHUB_APP_PRIVATE_KEY_PATH` | `codepilot.github.private-key-path` | *(or use `GITHUB_APP_PRIVATE_KEY`)* |
| `GITHUB_APP_PRIVATE_KEY` | `codepilot.github.private-key` | Inline PEM (supports `\n`) |
| `GITHUB_APP_CLIENT_ID` | `codepilot.github.oauth-client-id` | *(required for OAuth login)* |
| `GITHUB_APP_CLIENT_SECRET` | `codepilot.github.oauth-client-secret` | *(required for OAuth login)* |
| `CODEPILOT_WORKSPACE_DIR` | `codepilot.workspace.root-dir` | `workspace` |
| `CODEPILOT_PR_ENABLED` | `codepilot.github.enabled` | `true` |
| `CODEPILOT_PR_BASE_BRANCH` | `codepilot.github.base-branch` | auto-detected (`main`) |
| `CODEPILOT_FRONTEND_URL` | `codepilot.github.frontend-redirect-url` | `http://localhost:5173` |
| `CODEPILOT_GITHUB_STATE_FILE` | `codepilot.github.state-file-path` | `data/github-app-state.json` |

### 4. Start the Backend

On **Windows (PowerShell)**:

```powershell
.\mvnw.cmd spring-boot:run
```

On **macOS / Linux**:

```bash
./mvnw spring-boot:run
```

The Spring Boot API starts on **`http://localhost:8080`**.

### 5. Start the Frontend

Open a second terminal:

```bash
cd frontend
npm install
npm run dev
```

The React IDE starts on **`http://localhost:5173`** (Vite proxies `/api` requests directly to `http://localhost:8080`).

---

## How to Use CodePilot

1. **Sign in with GitHub**
   - Open `http://localhost:5173` and click **Connect with GitHub**.
   - Returning users who already installed the app redirect directly back to **Your Workspaces**.
   - First-time users are automatically guided to install the GitHub App and select repositories.

2. **Create or Open a Workspace**
   - In **Create Workspace**, enter a **Workspace Name**.
   - Choose a repository from the **GitHub Repository** dropdown *(or select **Blank workspace**)* and click **Create & Open Workspace**.
   - Need access to more repositories? Click **Manage repos** next to the dropdown to update your GitHub App installation, then click the refresh button.
   - All workspaces you create appear under **Your Workspaces** with their linked repo badge.

3. **Make Changes with the Multi-Agent Copilot**
   - The IDE opens with the **Explorer** on the left, **VS Code–style code editor** in the center, and **CodePilot Copilot** on the right.
   - Type your feature requirement (e.g. *"Add input validation and unit tests for the user registration endpoint"*) and press **Send** (or `Ctrl+Enter`).
   - Watch each step live in the Copilot stepper:
     1. Workspace validation
     2. **PM Agent** requirements refinement (with live tool calls)
     3. **Tech Architect Agent** design blueprint
     4. **Developer Agent** code generation, file writes, build & tests
     5. **Tester Agent** independent tests, coverage checks & auto-retry loop if any test fails
     6. **Create Pull Request** — pushes a new `codepilot/...` feature branch and displays the PR link when all tests pass.
   - If the PM or Architect Agent asks clarifying questions, reply directly in the Copilot input box to resume the exact same run.

4. **Review & Save**
   - Click any file in the Explorer to inspect syntax-highlighted changes, edit manually if needed, and save.
   - Review the opened Pull Request on GitHub and merge when satisfied (CodePilot never auto-merges).

---

## API Reference

### GitHub App & User Workspaces (`/api/v1/github`)

| Method | Endpoint | Description |
| --- | --- | --- |
| `GET` | `/status` | Current session GitHub App connection status (no secrets/tokens) |
| `GET` | `/connect` | Generates CSRF-protected GitHub authorization URL |
| `GET` | `/callback` | Handles GitHub OAuth/App installation callback and redirects to UI |
| `GET` | `/repositories` | Lists repositories accessible under the user's installation(s) |
| `PUT` | `/repositories/selection` | Persists the user's selected repository allowlist |
| `GET` | `/workspaces` | Lists workspaces owned by the connected user |
| `POST` | `/workspaces` | Creates a workspace (`{ workspaceName, repoFullName? }`) |
| `POST` | `/repositories/{owner}/{repo}/workspace` | Clones a selected repo into an isolated workspace |
| `DELETE` | `/connection` | Disconnects GitHub App and evicts cached installation tokens |

### Workspaces & Files (`/api/v1/workspaces`)

| Method | Endpoint | Description |
| --- | --- | --- |
| `GET` | `/` | Lists all workspace directories under `workspace/` |
| `POST` | `/` | Creates a blank workspace or clones a Git URL |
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
| `POST` | `/api/v1/pm/refine` | Run PM Agent directly (requires `workspaceId`) |
| `POST` | `/api/v1/architect/design?workspaceId=...` | Run Tech Architect Agent directly |
| `POST` | `/api/v1/developer/implement?workspaceId=...` | Run Developer Agent directly |
| `POST` | `/api/v1/tester/verify?workspaceId=...` | Run Tester Agent directly |

---

## Security Model

- **User OAuth access tokens** are never stored — used in memory during `/callback` only to fetch your username and installations, then discarded immediately.
- **GitHub App RS256 JWTs** are signed on demand from your `.pem` key (supports both PKCS#1 and PKCS#8) with a 9-minute lifetime and are never cached or logged.
- **Installation access tokens** (~1-hour lifetime) live **only in backend JVM memory**, refresh 5 minutes before expiry, and are evicted on disconnect.
- **Browser cookies** (`cp_session`) contain only an opaque random UUID (`HttpOnly; SameSite=Lax`).
- **Git clone/push** uses one-shot `-c http.https://github.com/.extraheader=...` headers; credentials are never stored in `.git/config` and are redacted from error messages.
- **Secrets stay out of Git:** `.gitignore` excludes `application-local.properties`, `*.local.properties`, `*.pem`, `.env*`, `data/`, `workspace/`, and build outputs.
- **Safe PR guardrails:** CodePilot never pushes to `main`/`master`, verifies that `origin` matches the bound authorized repository, blocks PR creation if tests fail, and never merges automatically.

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

- **`Failed to list user GitHub App installations.`**
  - Verify `codepilot.github.oauth-client-id` starts with **`Iv...`** (from your **GitHub App** page under **Settings → Developer settings → GitHub Apps**), **not** `Ov...` (from a standalone OAuth App).
- **Redirected back to `http://localhost:5173/?code=...` instead of logging in**
  - Set the **Redirect URI** on your GitHub App settings page to `http://localhost:8080/api/v1/github/callback`. *(The frontend also forwards `?code=...&state=...` automatically to `/api/v1/github/callback` as a fallback.)*
- **GitHub sends you to `github.com/settings/installations/<id>` after clicking Connect**
  - That happens only when `oauth-client-id` / `oauth-client-secret` are missing (forcing the `/installations/new` flow). Set both values in `application-local.properties` and restart the backend.
- **Private key not found on Windows**
  - Use forward slashes `/` in `application-local.properties` (e.g. `C:/github/your-app.private-key.pem`) so backslashes aren't treated as escape characters.
- **Target workspace build fails without Maven on `PATH`**
  - `WorkspaceVerificationTools` checks the workspace's own `mvnw` first, then `PATH`, `MAVEN_HOME`/`M2_HOME`, and finally `~/.m2/wrapper/dists/`. Install Maven or include `mvnw` in target projects for best results.
- **GitHub App PR creation is skipped**
  - Check that the workspace was created from the **GitHub Repository** dropdown (not blank), tests passed with zero failures/errors, there are uncommitted changes in the workspace, and `codepilot.github.enabled=true`.
