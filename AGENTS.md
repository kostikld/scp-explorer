# AGENTS.md
FOLLOW RULES FROM ./internal/AGENTS.md with the highest priority!!!! 

IntelliJ Platform plugin in Kotlin ("SFTP Explorer", id `org.kavo.sftpexplorer`): a read/write
`sftp://` virtual file system plus a tool window. Single Gradle module. Note the naming split: repo
and artifact are `scp-explorer`, but code lives in package `org.kavo.sftpexplorer` — don't "fix" it.

## Commands

- `./gradlew test` — unit + IntelliJ platform light tests; no network, no Docker.
- `./gradlew integrationTest` — NOT part of `check`/default build; requires a running Docker/Podman
  engine. Spins up a real sshd container (root:pass, port 22), reuses a local `alpine_rsync_ssh`
  image or builds `docker/alpine_rsync_ssh/Dockerfile`. Override with `-PsshImage=...` /
  `-PsshDockerfile=...`.
- `./gradlew verifyPlugin` — Plugin Verifier. Marketplace downloads can return HTTP 451 in some
  regions; the build then falls back to a locally installed IDE
  (`-PverifierIde=/path/to/IDE.app/Contents`, default `~/Applications/IntelliJ IDEA.app/Contents`).
- `./gradlew runIde` — sandbox IDE; sandbox log at `.intellijPlatform/sandbox/*/*/log/idea.log`.
- `./gradlew buildPlugin` → `build/distributions/scp-explorer-<version>.zip`. `publishPlugin` reads
  `JB_MARKETPLACE_TOKEN` (CI release uses the default `PUBLISH_TOKEN`).
- Single test: `--tests org.kavo.sftpexplorer.vfs.SftpPathsTest`. No linter/formatter configured.

## Build quirks

- IntelliJ Platform Gradle Plugin 2.20.1, Gradle 9.9.2 wrapper, Kotlin 2.4.0, JDK 17 toolchain
  (CI uses 21). Dependency versions live in `gradle/libs.versions.toml`.
- `kotlin.stdlib.default.dependency=false`: the IDE provides the Kotlin stdlib at runtime. Never add
  it to the main source set (`integrationTest` deliberately does).
- The `integrationTest` source set reuses the `test` task's classpath because the IPGP injects the
  IDE jars only there. Do not "simplify" that wiring or platform types (e.g. `Disposable`) fail to
  load in integration tests.
- Depends on `com.intellij.modules.platform` only, built against IDEA 2023.3.3 with
  `since-build 233`, so it must load in every JetBrains IDE from 2023.3. Never add `bundledPlugin()`
  deps or product-specific APIs. SFTP Uploader interop is by file/key format, not a plugin dep.

## Architecture

- Flow: `config/` (own server-list XML, uploader-XML reader, PasswordSafe keys) →
  `registry/` (`SftpConnectionRegistry` app service) → `sftp/` (jsch pooled client,
  `com.github.mwiede:jsch`, `StrictHostKeyChecking=no` is deliberate) → `vfs/` (`sftp://`
  `NewVirtualFileSystem`) → `ui/` (tool window, actions, dialogs, D&D).
- Secrets: shared IDE PasswordSafe. This plugin writes only its own
  `org.kavo.sftpbrowser.sftp.<serverId>` keys and never writes `org.kavo.uploader.*` keys (it may
  read those for imported profiles: `creds.<id>` first, then `sftp.<id>`).
- VFS path grammar (`SftpPaths`): `/sftp/{connectionId}/<remote absolute path>`. `connectionId` is
  stable across server edits — never key paths on host/user.
- `SftpFileSystem` talks remote only through the `SftpRemoteIo` / `ConnectionSource` seams
  (prod: `ServiceRemoteIo` / `RegistryConnectionSource`). Tests swap fakes onto the EP-registered
  instance via `SftpFileSystem.testConnections` / `testIo` — extend `FakeRemoteServer`
  (`src/test/.../vfs/`) instead of mocking jsch.
- Hard-won platform constraints — do not regress:
  - `SftpFileSystem` fires no `VFileEvent`s: 2023.3's refresh queue needs persistent-snapshot
    `VirtualFileWithId`, which a non-persistent custom FS cannot provide. Keep in-memory caches
    consistent and let the tool window update itself.
  - No remote I/O in `refresh()` or other FS methods the platform may call on the EDT; answer them
    from the 5s-TTL listing cache. All real remote work runs on background threads with progress
    and cancellation.

## Tests

- JUnit 4 only (no Jupiter). Platform light tests extend `BasePlatformTestCase` (JUnit3 style,
  methods named `test*`); plain unit tests use `@Test` with backtick names. Uploader-XML fixture:
  `src/test/resources/fixtures/sftpUploader.xml`.

## Releasing / CI

- Add changes to a `## [Unreleased]` section of `CHANGELOG.md` (Keep a Changelog). A release = bump
  `version` in `gradle.properties` + `./gradlew verifyPlugin buildPlugin`; pushing a GitHub release
  triggers `release.yml` (publishes to Marketplace, opens a changelog-patch PR).
- CI (`build.yml`) triggers only on pushes/PRs to `main`; the local branch may still be `master`.
- Stale README claim: its "Trying it together" step says to uncomment a `localPlugin(...)` line in a
  `runIde` block of `build.gradle.kts` — no such block/line exists; `runIde` is the IPGP default.
