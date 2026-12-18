# Agentic Engineering Support

> Works with [**toolarium-agentic-engineering**](https://github.com/toolarium/toolarium-agentic-engineering) — install and configure [Claude Code](https://docs.anthropic.com/en/docs/claude-code/overview) user settings for toolarium Gradle projects with a single command via [common-build](https://github.com/toolarium/common-build).

## Overview

The [toolarium-agentic-engineering](https://github.com/toolarium/toolarium-agentic-engineering) project provides [Claude Code](https://docs.anthropic.com/en/docs/claude-code/overview) user settings tailored for toolarium projects, including those built with common-gradle-build. It is installed via [common-build](https://github.com/toolarium/common-build):

```bash
cb --install agentic-engineering
```

This downloads the release archive and runs the setup script to install or update Claude Code configuration in your home directory (`~/.claude` on Linux/macOS, `%USERPROFILE%\.claude` on Windows).

## What Gets Installed

The setup configures Claude Code with (your own settings, skills and agents are kept):

- **Rules** — generic working rules for every session, including the agent part of the Definition of Done
- **Permissions** — deny/ask rules (e.g. no `git commit`/`git push`, no access to credentials); the `auto` and `bypassPermissions` modes are disabled
- **Hooks** — credential and override checks, project type and organization context, organization hooks, data privacy
- **Skills** — on-demand guideline sets that the agent loads when a task touches their topic
- **Agents** — a read-only `reviewer` subagent that checks changes

## Project Type Context

common-gradle-build projects declare their type in `gradle.properties`:

```properties
projectType = java-library
```

The `project-type-context.sh` SessionStart hook reads this value and automatically adds the relevant skills to the session context. No manual configuration is needed — the agent loads the right guidelines for the project it is working in.

### Skills per project type

| Project type | Description | Skills loaded |
|---|---|---|
| `java-library` | Standard Java library with compilation, testing, publication, and signing | `toolarium-common-build`, `toolarium-common-gradle-build`, `toolarium-java-coding-standards`, `toolarium-java-testing`, `toolarium-documentation` |
| `java-application` | Executable Java application with shadow/fat jar and container support | same as `java-library` + `toolarium-dockerfile` |
| `quarkus` | Quarkus REST service with optimized JVM options and Alpine container support | `toolarium-common-build`, `toolarium-common-gradle-build`, `toolarium-java-coding-standards`, `toolarium-java-testing`, `toolarium-quarkus-health-checks`, `toolarium-dockerfile`, `toolarium-documentation` |
| `quarkus-database` | Quarkus service with database support (auto-detected when `quarkus-jdbc` or `quarkus-liquibase` appears in `build.gradle`) | same as `quarkus` + `toolarium-liquibase` |
| `container` | Container image building with Docker/nerdctl | `toolarium-common-build`, `toolarium-common-gradle-build`, `toolarium-dockerfile`, `toolarium-documentation` |
| `kubernetes-product` | Kubernetes deployments with manifest generation and product assembly | same as `container` |
| `nuxtjs` | Nuxt.js with TypeScript support and localization | same as `container` |
| `react` | React single-page application projects | same as `container` |
| `vuejs` | Vue.js single-page application projects | same as `container` |
| `openapi` | OpenAPI spec generation using the openapi-generator plugin | `toolarium-common-build`, `toolarium-common-gradle-build`, `toolarium-documentation` |
| `config` | Configuration package projects (properties, YAML) | same as `openapi` |
| `script` | Shell/bash script projects with distribution archives | same as `openapi` |
| `documentation` | AsciiDoctor documentation rendering to HTML and PDF | same as `openapi` |
| `organization-config` | Organization-level configuration and policy management | same as `openapi` |
| `testing` | End-to-end testing with Playwright, container-based test execution | same as `openapi` + `toolarium-java-coding-standards`, `toolarium-java-testing`, `toolarium-dockerfile` |

Organizations can extend any list by adding a matching `project-types/<type>.txt` file to their
[organization config](https://github.com/toolarium/common-build/blob/master/docs/organization-config.md) `agentic/` folder. Use `include <type>` to reuse an existing list.

## Organization Layer

An organization adds its own configuration on top of the generic setup — it can only add, never weaken. It lives in
the [organization config](https://github.com/toolarium/common-build/blob/master/docs/organization-config.md)
repository; a new `organization-config` project gets samples of all files:

```
agentic/
  rules.md                  ← short organization rules, added to every session
  definition-of-done.md     ← the organization's Definition of Done, added to every session
  permissions.txt           ← deny <rule> | ask <rule>, one per line
  skills/<name>/SKILL.md    ← organization guidelines, read when a task needs them
  project-types/<type>.txt  ← organization skills per project type
  hooks.json                ← organization hooks (same format as "hooks" in settings.json)
  hooks/                    ← the hook scripts, referenced as ${AGENTIC_ORGANIZATION_DIR}/hooks/<name>.sh
conf/
  custom-data-protection-words.txt  ← protected words (data privacy)
  custom-data-protection-key.txt    ← optional shared token key (a secret)
```

The organization is resolved **per project**, the same way the build does: the project's git remote URL selects the
organization config in `.cb-custom-config`. The hooks do this at the start of every Claude Code session, so a change
takes effect in the next session after cb has fetched it. The exception is `permissions.txt`: Claude Code can't
switch permissions per project, so `cb --install agentic-engineering` merges the deny/ask rules of all organization
configs found into `~/.claude/settings.json`; re-run it after a change.

Several organizations can share a **general config** (same layout, its own repository). An organization inherits
it by fetching it into `parent/` from its `bin/cb-custom.sh`/`.bat` (`customConfigUpdateEnd`, calling
`agentic-parent-update` of toolarium-agentic-engineering); its content is combined with the organization's, and the
organization wins on skill names and on the data-privacy key. The generated `agentic/README.md` shows the snippet.

Samples are created inactive where needed (`hooks.json.example`, `SKILL.md.example`,
`custom-data-protection-words.txt.example`); rename them to activate them. No key sample is created: the key is a
secret, add it only if access to the organization config repository is restricted.

For details see the [organization layer](https://github.com/toolarium/toolarium-agentic-engineering/blob/main/docs/organization-layer.md)
and [data privacy](https://github.com/toolarium/toolarium-agentic-engineering#data-privacy) documentation.

## Project Configuration File

Checking in a `.toolarium-agentic-engineering` file in the project root allows project-level configuration:

```properties
# hooks = off   Disable all toolarium hooks for this project (credential and override checks,
#               project type and organization context, organization hooks, data privacy).
#               Only together with a dated row in the Overrides table of AGENTS.md or CLAUDE.md
#               that names toolarium-agentic-engineering; without it the hooks stay active.
```

An empty (or comment-only) file keeps all hooks enabled and serves as a marker that the project
participates in toolarium-agentic-engineering support. Only a human may create or change the file: the agent is
denied editing it, also through the shell.

## See Also

- [toolarium-agentic-engineering](https://github.com/toolarium/toolarium-agentic-engineering) — the upstream project
- [common-build](https://github.com/toolarium/common-build) — toolchain and package management
- [common-gradle-build](https://github.com/toolarium/common-gradle-build) — back to main documentation
