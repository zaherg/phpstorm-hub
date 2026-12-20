# PhpStorm Hub

> [!IMPORTANT]
> This repository is archived and no longer maintained.
> Use JetBrains Air local worktrees with `.air/worktree.json` or `.worktreeinclude` and Google Antigravity `Orchestrator (Neon)`, `Orchestrator (Carbon)`, or `/swarm` instead.

PhpStorm Hub runs one orchestrator session in PhpStorm's native AI Chat. It delegates scoped coding tasks to background ACP executors in isolated Git worktrees.

> [!WARNING]
> This plugin is a personal project built for personal use. It spawns local agent processes, edits files, creates Git worktrees, and runs commands on your machine. Use it at your own risk, with no warranty or support guarantee.

## Requirements

Verify that your environment meets these requirements before you build or install the plugin:

- PhpStorm `2026.3`, build series `263.*`, with the bundled **Git4Idea** and **MCP Server** plugins enabled.
- A trusted Git project with at least one commit.
- At least one externally authenticated ACP agent installed in PhpStorm, such as Google Antigravity or pi ACP. You can also configure a custom ACP command in plugin settings.
- A Java 25 runtime, such as PhpStorm's bundled JetBrains Runtime, to build from source.

## Install from the custom plugin repository

Add this repository's `updatePlugins.xml` feed in PhpStorm to install prebuilt releases and receive in-IDE updates.

1. Open **Settings**, then **Plugins** in PhpStorm.
2. Click the gear icon and select **Manage Plugin Repositories**.
3. Click the **+** button and add this URL:

	```text
	https://raw.githubusercontent.com/zaherg/phpstorm-hub/main/updatePlugins.xml
	```

4. Click **OK** to save the repository list.
5. Open the **Marketplace** tab, search for `Hub (Orchestrator & Executors)`, and click **Install**.
6. Restart PhpStorm when prompted.

If PhpStorm shows `Cannot update plugin. Choose where it was installed from to receive updates.` after a disk install, add the repository URL above. Next, click the warning link on the plugin and select the custom repository. You can also run **Initialize Missing Plugin Update Sources** from **Find Action**.

## Build and install from source

1. Set `JAVA_HOME` to a Java 25 runtime and run the Gradle test and build tasks.

	```bash
	JAVA_HOME="/path/to/PhpStorm.app/Contents/jbr/Contents/Home" ./gradlew test buildPlugin
	```

	To build against a local PhpStorm installation instead of a fetched `2026.3` distribution, pass `-PlocalPhpStormPath`:

	```bash
	JAVA_HOME="/path/to/PhpStorm.app/Contents/jbr/Contents/Home" ./gradlew -PlocalPhpStormPath="/path/to/PhpStorm.app" test buildPlugin
	```

2. Locate the installable archive at `build/distributions/phpstorm-hub-0.1.6.zip`.
3. Open **Settings**, then **Plugins** in PhpStorm.
4. Click the gear icon and select **Install Plugin from Disk**.
5. Select `build/distributions/phpstorm-hub-0.1.6.zip` and restart PhpStorm when prompted.

## Configure PhpStorm Hub

![Orchestrator Hub settings panel in PhpStorm](docs/images/orchestrator-hub-settings.jpg)

1. Open **Settings**, then **Tools**, then **Orchestrator Hub**.
2. Select an installed ACP agent under **Default Executor**.
3. Click **Refresh Models** to probe live ACP `configOptions`.
4. Select your default executor model, mode, and thought level.
5. Keep **Create isolated Git worktree per executor** enabled so each task runs on its own branch under `.hub-worktrees/`. PhpStorm excludes `.hub-worktrees/` from indexing.
6. Review **Clone gitignored paths**. The default value is `vendor, .env, .env.testing`. On macOS, the plugin copies those paths into new worktrees with APFS clonefile.
7. Select an **Executor approval policy** and save your settings.
8. Open **Settings**, then **Tools**, then **AI Assistant**, then **Agents**.
9. Confirm that **Pass IntelliJ MCP server** is enabled so your AI Chat agent can reach PhpStorm's bundled MCP server.

## Use with `$phub`

Install the bundled `$phub` skill to give the orchestrator agent a fixed delegation and review protocol.

1. Open **Settings**, then **Tools**, then **Orchestrator Hub**.
2. To install the skill for the current project, click **Install $phub Skill (Project)**. To install it for all projects, click **Install $phub Skill (Global)**. Project installs write `.agents/skills/phpstorm-hub/SKILL.md`. Global installs write `~/.agents/skills/phpstorm-hub/SKILL.md`, plus `~/.gemini/config/skills/phpstorm-hub/SKILL.md` when `~/.gemini/config` exists.
3. Open one chat in PhpStorm's native AI Chat and select your orchestrator agent and model.
4. Send `$phub <goal>` to start orchestration. The skill uses `$phub` so it does not collide with Zed Hub's `$orch` skill. It also triggers on `$orch` when `hub_status` and `hub_dispatch_task` are available.
5. Supervise executors in the **Hub Executors** tool window.

With the `$phub` skill active, the orchestrator follows a fixed workflow. It inspects `hub_status`, splits the goal into disjoint subtasks, and reuses one `sessionTitle` per chat. It waits with `hub_await_reports`, stops when a task enters `waiting_input`, checks `hasUncommittedChanges` before approval, and calls `hub_finish_session` at the end.

## Use without `$phub`

You do not have to install the `$phub` skill to use PhpStorm Hub. When **Pass IntelliJ MCP server** is enabled, PhpStorm exposes six Hub MCP tools to any AI Chat agent or connected MCP client.

1. Open PhpStorm's native AI Chat and select an agent that can call PhpStorm's bundled MCP server.
2. Ask the agent in plain language to delegate work through the Hub MCP tools. You can also name the tools directly in your prompt or in a custom skill.
3. Supervise output, approvals, diffs, and merges in the **Hub Executors** tool window.

The plugin registers these six MCP tools on PhpStorm's bundled MCP server:

- `hub_status` returns the configured executor profile, installed ACP agents, and current tasks.
- `hub_dispatch_task` spawns a background ACP executor for a scoped task with `title`, `instructions`, and optional `sessionTitle` arguments using the executor and model configured in Settings.
- `hub_await_reports` waits up to 45 seconds for comma-separated `taskIds` to complete, fail, or enter `waiting_input`.
- `hub_request_changes` sends review feedback to an existing executor session for another revision.
- `hub_approve_task` marks a completed task approved, stops its executor process, and keeps its Git branch.
- `hub_finish_session` stops all active Hub executors and ends the orchestration session.

Without the `$phub` skill, the agent does not receive built-in workflow rules. Include these instructions in your prompt when you need them:

- Stop and ask for input when `hub_await_reports` returns `waiting_input`.
- Reuse one `sessionTitle` across related tasks so **Hub Executors** groups them together.
- Check `hasUncommittedChanges` before you approve or merge a branch.

## Supervise executors in the tool window

Open the **Hub Executors** tool window at the bottom of PhpStorm to manage active and completed tasks:

- Search tasks by title, chat group, or task ID, and collapse or expand `sessionTitle` groups.
- Read live executor logs and approve or deny prompted actions.
- Click **View Diff** to inspect branch changes in PhpStorm's native side-by-side diff viewer.
- Click **Copy Path**, **Retry**, **Cancel**, **Merge Branch**, or **Clean Worktree** to act on the selected task.
- Select **Force clean** to delete worktrees with unmerged changes without a confirmation dialog.
- Click **Clean Orphans** to remove leftover directories in `.hub-worktrees/`.
- Click **Stop All** to terminate every active executor.
