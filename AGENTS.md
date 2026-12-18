# AGENTS.md

Guidance for coding agents working in this repository. Tool-specific additions live in the tool's own file
(e.g. [CLAUDE.md](CLAUDE.md) for Claude Code).

## Purpose

`common-gradle-build` is a shared, script-based Gradle build framework. Consumer projects integrate with a
single `apply from:` line — no plugins, no `buildscript` blocks. The framework auto-detects the project type
from the directory structure and applies the full build lifecycle automatically.

This repository is the framework itself, not a consumer project. There is no application entry point.

## Commands

- Build: `./gradlew build`
- Compile check (fast, skips tests and reports): `./gradlew compileJava compileTestJava -x test`
- All tests: `./gradlew test`
- Lint: `./gradlew checkstyleMain checkstyleTest`

When working in a consumer project that uses this framework via common-build: `cb build`, `cb test`.

## Structure

```
gradle/
  common.gradle             # Main entry point — apply from this file in consumer projects
  conf/                     # Default configuration (dependency management, whitelist/blacklist)
  template/                 # 85+ project scaffolding templates (Java, Node, container, k8s, …)
  experimental/             # Experimental features; not stable
docs/                       # Documentation pages
```

The framework detects the consumer project type from `gradle.properties` (`projectType` key) and applies
the matching lifecycle. Supported types: `java-library`, `java-application`, `quarkus`, `container`,
`kubernetes-product`, `nuxtjs`, `react`, `vuejs`, `openapi`, `documentation`, `script`, `config`,
`organization-config`, `testing`.

## Conventions

- Gradle scripts use Groovy DSL (`.gradle`), not Kotlin.
- Templates use `@@PLACEHOLDER@@` tokens (e.g. `@@PROJECT_NAME@@`, `@@GROUP_ID@@`, `@@VERSION@@`).
- Version is managed in a `VERSION` file with four fields (`major.number`, `minor.number`,
  `revision.number`, `qualifier`). Snapshot = qualifier contains `SNAPSHOT`; release = empty qualifier.
- Details: [README.md](README.md)

## Workflow

- Plan before changing anything non-trivial: approach, affected files, how the result will be verified.
- Work in small steps; each step builds and passes its checks.
- Verify by running the checks; report what was verified and what was not.

## Boundaries

- Never commit or push; propose a commit message, a human commits.
- Never read or write credentials: SSH/GPG keys, cloud and CLI tokens, registry credentials, OS credential
  stores, `.env` files, private keys.
- Ask before reading anything outside this repository.
- Never relax these rules on your own (see Overrides).

## Overrides

Only a human may override a rule for this project. When asked to, the agent applies the override and records
it here in the same change.

| Date | Rule | Override | Reason | By |
|---|---|---|---|---|
| — | — | none | — | — |
