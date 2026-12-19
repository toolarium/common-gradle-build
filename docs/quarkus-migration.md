# Quarkus Migration

This document describes the Quarkus migration tool in `gradle/build-element/quarkus/migration/`. It migrates Quarkus services built with [common-build](https://github.com/toolarium/common-build) / common-gradle-build to a newer Quarkus line (today 3.20 → 3.40 → 4.0): it rewrites the mechanical changes and writes a markdown report of what needs a decision or a review. The only input it relies on is the `quarkusPluginVersion` in the `gradle.properties` of a service.

## Overview

Every Java file is a single source file without dependencies, started with the Java source launcher (Java 17+, Java 21 recommended). Nothing has to be built.

| File | Purpose |
|------|---------|
| `gradle/build-element/quarkus/migration/QuarkusMigrationLauncher.java` | Selects the target line and chains the migrations |
| `gradle/build-element/quarkus/migration/3.40/QuarkusMigration.java` | Migration 3.20 LTS → 3.40 |
| `gradle/build-element/quarkus/migration/4.0/QuarkusMigration.java` | Migration 3.40 LTS → 4.0 |
| `gradle/quarkus.gradle` | Starts the migration in the build (`validateQuarkusVersion`) |
| `test/quarkus-migration/quarkus-migration-launcher-test.sh` | Tests of the launcher, end to end called as the build does |
| `test/quarkus-migration/<line>/quarkus-migration-test.sh` | Tests of one migration |
| `test/quarkus-migration/<line>/fixture/` | The services before the migration |
| `test/quarkus-migration/<line>/expected/` | The services after the migration |

## Started by the Build

The build starts the migration itself, the same way it updates the Quarkus version: every build of a Quarkus service compares its `quarkusPluginVersion` with `defaultQuarkusPluginVersion` (see `gradle/build-element/base/defaults.gradle`).

| Service | Build |
|---------|-------|
| Older, on the same line (e.g. 3.20.6.1 → 3.20.6.2) | Updates `quarkusPluginVersion` in `gradle.properties` |
| Older, with a migration line up to the default (e.g. 3.20 → 3.40) | Runs the migration with `--apply`, writes `quarkus-migration.md` to the service and stops: review the changes (`git diff`) and the report, then restart the build |
| Release build | No migration: a warning |
| Older than 3.x | The update of 2.x → 3.x as before (`javax` → `jakarta`) |

The migration needs Gradle running on Java 17 or newer and takes the Java of the build. A migration line is rolled out by raising `defaultQuarkusPluginVersion` (e.g. to `3.40.2.1`). New projects start on `quarkusPluginVersion`, which defaults to `quarkusLtsVersion` (today `3.40.2.1`), independent of it: existing services stay on their line until `defaultQuarkusPluginVersion` is raised. Delete `quarkus-migration.md` after the review; it is allowed in the project root.

## Started by Hand

A single service is migrated to the current LTS, `quarkusLtsVersion` in `gradle/build-element/base/defaults.gradle` (today `3.40.2.1`), without raising `defaultQuarkusPluginVersion`:

```bash
cb migrate-quarkus-lts             # migrates to the LTS
cb migrate-quarkus-lts -Preport    # dry run: only quarkus-migration.md is written, nothing is changed
```

| Service | `cb migrate-quarkus-lts` |
|---------|--------------------------|
| On an older line (e.g. 3.20) | Runs the migration as the build does (`--apply`, `quarkus-migration.md` in the service) and stops: review the changes and restart the build |
| On the LTS line, older version (e.g. 3.40.1.1) | Raises `quarkusPluginVersion` to the LTS version and stops: restart the build |
| On the LTS version or newer | Nothing to migrate, the build stops |
| Release build | No migration, the build stops |

The build also stops after a dry run. When the LTS moves on (e.g. to a 4.x line), only `quarkusLtsVersion` is raised; the command stays the same.

## Dry Run of a Folder

To see in advance what would change, e.g. for all services in a folder before raising `defaultQuarkusPluginVersion`, start the launcher directly (Java 17+; `<cgb>` is the common-gradle-build folder):

```bash
# dry run to the default line (3.40): nothing is written, the markdown report lists what would change
java -Dstdout.encoding=UTF-8 -Dquarkus.migration.home=<cgb>/gradle/build-element/quarkus/migration <cgb>/gradle/build-element/quarkus/migration/QuarkusMigrationLauncher.java ~/projects

# dry run up to 4.0 (3.20 services run 3.40 first), the report written to a file
java -Dstdout.encoding=UTF-8 -Dquarkus.migration.home=<cgb>/gradle/build-element/quarkus/migration <cgb>/gradle/build-element/quarkus/migration/QuarkusMigrationLauncher.java 4 --report quarkus-migration.md ~/projects
```

A directory is either a service or a parent directory whose sub directories are services. `--apply` writes the changes, as the build does.

| Argument | Target |
|----------|--------|
| none | `3.40` (`DEFAULT_LINE` in the launcher) |
| `3.40`, `4.0` | Exactly this line |
| `4` | The newest line of this major version (numeric: `4.10` is newer than `4.9`) |
| `3.40.1.2` | The line `3.40`, with this exact version (`--target 3.40.1.2`) |

| Option | Description |
|--------|-------------|
| `--apply` | Write the changes (default: dry run) |
| `--allow-dirty` | Migrate services with uncommitted git changes |
| `--report <file>` | Write the markdown report to a file |
| `--target <version>` | Use this exact Quarkus version |
| `--help` | Show the usage and the available migrations |

A target without a migration (e.g. `5`) stops with the available ones. A directory named like a version is passed as `./<name>`.

## Target Selection

The launcher reads the `quarkusPluginVersion` of every service first:

- **On the target line or newer** — not migrated, the summary says *already on Quarkus …, nothing to migrate*.
- **Older** — runs every available migration above its version up to the target, one after the other. A 3.20 service with target `4` runs 3.40 and then 4.0, a 3.40 service only 4.0.
- **Older than the rules of a migration** (e.g. 3.6.9 for the 3.40 migration, whose rules start at 3.20) — migrated with a warning in the report to review the changes in between by hand.

With `--apply` the uncommitted git changes are checked once before the first migration (`--allow-dirty` overrides), the migrations then write one after the other; the whole chain ends up as one reviewable change. A dry run of a chain applies the earlier migrations to a temporary copy of the service, so the later ones report on the migrated state. A failing migration stops the later ones.

| Line | Rules from | Default version | Reference |
|------|------------|-----------------|-----------|
| `3.40` | 3.20 LTS | `3.40.2.1` | Quarkus migration guides 3.21 … 3.40, security release 3.40.2.1 |
| `4.0` | 3.40 LTS | `4.0.2.1` | Quarkus migration guide 4.0, security release 4.0.2.1 |

See the [Quarkus migration guides](https://github.com/quarkusio/quarkus/wiki/Migration-Guides). Quarkus 4 needs Gradle 9.6 or newer.

### Organization Libraries (4.0)

An organization's own libraries must be released for Quarkus 4 (Jackson 3, Hibernate ORM 8, Java 21) before a service which uses them can move. The 4.0 migration takes the `projectGroupId` of the service from its `gradle.properties` and reports every dependency of this group:

```properties
projectGroupId           = com.example
```

The group includes its sub groups (`com.example` matches `com.example.platform:example-client`), a name prefix does not (`com.example` does not match `com.exampleother:other-client`). A service without `projectGroupId` gets no such check. Libraries of a sibling group (e.g. `com.example.platform` for a service in `com.example.shop`) are not reported.

## What a Migration Does

- **Rewrites** the mechanical changes and keeps charset (UTF-8 / ISO-8859-1) and line endings. Properties are rewritten also on profiles, named datasources and commented entries.
  - **3.40** — `quarkusPluginVersion`, the renamed artifacts (`quarkus-junit5*` → `quarkus-junit*`, `hibernate-jpamodelgen`, `lz4-java`, Panache Next), the renamed or removed properties (`database.generation` → `schema-management.*`, `*.enable` → `*.enabled`, `quarkus.http.cors`, `jdbc.enable-metrics`, `quarkus.https.*`, `native-image-profile`) and moved classes (`InjectMock`, TLS providers). A service with a log file in its tests (`%test.quarkus.log.file.*`) gets `%test.quarkus.log.file.rotation.rotate-on-boot = false`.
  - **4.0** — `quarkusPluginVersion`, the artifacts whose relocations are dropped (`quarkus-junit5*`, `quarkus-webjars-locator`, Panache Next, …), the Jackson 3 group ids and packages (`com.fasterxml.jackson.core|databind` → `tools.jackson.*`, `JsonProcessingException` → `JacksonException`; `com.fasterxml.jackson.annotation` stays), the removed properties with a direct replacement (`quarkus.package.*` → `quarkus.package.jar.*`, `*.async` → `*.async.enabled`, Hibernate ORM `fetch.*`, `pkce-secret` → `state-secret`, `quarkus.mailer.ssl` → `tls`, …) and moved classes (Micrometer `prometheusmetrics`, Quarkus Data `record`).
- **Reports** what needs a decision as *Action required* and the behaviour changes to review as *To check*. File paths in the report always use `/`, on every platform.
- **Skips** a service on the target line or newer, and with `--apply` a service with uncommitted git changes (not when started by the build, which passes `--allow-dirty`). A rerun changes nothing.

The rewrite does not replace the review: build every service with `cb` afterwards and work through the report.

## Adding a Migration

A new migration gets its own directory `gradle/build-element/quarkus/migration/<line>/` with a `QuarkusMigration.java` (constants `SOURCE_LINE`, `TARGET_LINE`, `DEFAULT_TARGET_VERSION`), and its tests in `test/quarkus-migration/<line>/`. The launcher finds it without any change; the default target changes only when `DEFAULT_LINE` in the launcher is raised. Keep `DEFAULT_LINE` and `DEFAULT_TARGET_VERSION` in step with `defaultQuarkusPluginVersion` in `gradle/build-element/base/defaults.gradle`.

## Tests

```bash
bash test/quarkus-migration/quarkus-migration-launcher-test.sh   # target selection, version check, chaining, end to end
bash test/quarkus-migration/3.40/quarkus-migration-test.sh       # the 3.40 migration
bash test/quarkus-migration/4.0/quarkus-migration-test.sh        # the 4.0 migration
```

The suites also run as part of `bash test/template/run-all-tests.sh` (skipped without Java 17+). The scripts find the tool relative to their own location (`gradle/build-element/quarkus/migration` from the repository root), so the `gradle/` and `test/` layout must be kept. They need `bash`, `java` (or `JAVA_HOME`) and, for the uncommitted changes test, `git`.

`fixture/` and `expected/` are compared byte by byte (ISO-8859-1 files, CRLF and LF line endings): they are excluded from line ending conversion in `.gitattributes` (`-text`).

## See Also

- [Quarkus migration guides](https://github.com/quarkusio/quarkus/wiki/Migration-Guides) — the upstream migration notes per release
- [common-build](https://github.com/toolarium/common-build) — toolchain and package management
- [common-gradle-build](../README.md) — back to main documentation
