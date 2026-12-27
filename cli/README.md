# CodePilot CLI

Run CodePilot directly inside **VS Code's integrated terminal**, PowerShell, bash, or zsh on **any local project directory** — no browser required.

Zero external npm dependencies (requires **Node.js 18+**).

## Install Globally (One-Time)

```bash
cd cli
npm link
```

Now the `codepilot` command is available everywhere on your machine.

## Usage

Open any project folder in VS Code (or your terminal) and run:

```bash
cd /path/to/your-project

# Interactive REPL (like Claude Code)
codepilot

# Or one-shot requirement / project question
codepilot "explain how authentication works in this repo"
codepilot "add input validation and unit tests for POST /api/add"
```

### Other Commands

```bash
codepilot login     # Connect GitHub via zero-secret Device Flow
codepilot status    # Show backend, GitHub, and workspace status
codepilot logout    # Disconnect GitHub session
codepilot --help    # Show all flags
```

### Options

- `--dir <path>` — target a different directory instead of current directory
- `--retries <0-3>` — max Developer ⇄ Tester retry attempts (default `1`)
- `--url <url>` — backend URL (default `http://localhost:8080`)
- `--no-start` — don't auto-start the local Spring Boot backend

> If the backend isn't running yet, `codepilot` automatically starts it from the CodePilot repo (set `CODEPILOT_HOME` if needed) and logs server output to `~/.codepilot/server.log`.
> Your opaque CLI session ID lives at `~/.codepilot/session.json` — **zero GitHub tokens or API keys are ever saved there**.
