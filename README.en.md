<div align="center">

<img src="harness-web/public/harness-icon.svg" alt="Java Harness" width="76" height="76" />

# Java Harness

[简体中文](README.md) · English

**A local-first AI coding workbench**

Connect a model you choose, open a Git repository and review proposed edits before applying them. Use separate worktrees to explore different changes in parallel.

[Download](https://github.com/song782360037/java-harness/releases/latest) · [Build from source](#build-from-source) · [Contribute](CONTRIBUTING.md)

</div>

![The bot team workspace and an interactive HTML preview](docs/assets/preview-bots.jpg)

## Start a task

1. Download the [desktop release](https://github.com/song782360037/java-harness/releases/latest) for your system. The installers bundle a Java runtime.
2. Open **Settings → Models and providers** (设置 → 模型与提供商). Configure a local gateway or a service compatible with OpenAI Chat Completions. Enter the endpoint, credentials and model name.
3. Start a new task in a trusted repository. Try “Find the tests for this module and explain how to run them without changing files.” Check the proposed commands and their working directory before approving them.

| Platform | Desktop package |
| --- | --- |
| Windows x64 | Setup `.exe` |
| macOS | `arm64.dmg` for Apple Silicon or `x64.dmg` for Intel |
| Linux x64 | `.AppImage` or `.deb` |

The standalone server JAR requires Java 21. See the [desktop guide](docs/desktop.md) for installation paths and updates.

## How it works

- **Review changes.** Inspect Git diffs, create a worktree per session and fork or rewind from checkpoints. Use `Ctrl/Cmd+K` to open the command palette.
- **Delegate work.** Give bots distinct roles, schedule recurring tasks and add manual review steps to workflows. Connect external tools through MCP and delegate to compatible agents through ACP.
- **Keep context.** Trace a memory back to its source and correct it. Compare usage from local logs for Java Harness, Claude Code, Codex, Antigravity, WorkBuddy and Qoder.
- **Connect optional channels.** Start and follow tasks through WeChat ClawBot, WeCom, Feishu, Telegram or QQ. Desktop control is disabled by default.

| Workflow review | Memory and sources |
| --- | --- |
| ![Workflow with human review steps](docs/assets/preview-flows.jpg) | ![Memory topics and links](docs/assets/preview-memory.jpg) |

## Data and permissions

The main service listens on `127.0.0.1` by default and stores sessions and memory locally. Remote models can receive prompts, relevant code, tool results and screenshots. External tools and messaging channels can also send data to their services.

Commands run with your operating system account's privileges. Use trusted workspaces, review approvals and check which services will receive project data before enabling integrations.

## Build from source

Set `JAVA_HOME` to JDK 21 and install Node.js 22.12+ with npm. The repository includes the Maven wrapper.

```bash
git clone https://github.com/song782360037/java-harness.git
cd java-harness
npm --prefix harness-web ci
npm --prefix harness-web run build
sh ./mvnw -B -ntp -Pweb clean verify
java -jar harness-server/target/harness-server-*.jar
```

On Windows, use `.\mvnw.cmd -B -ntp -Pweb clean verify` and pass the exact JAR filename to `java -jar`. Open [the local workbench](http://127.0.0.1:8080/). The server writes to `data/` under its working directory by default.

[Development guide](docs/usage-and-development.md) · [Runtime behavior](docs/runtime.md) · [MIT License](LICENSE)
