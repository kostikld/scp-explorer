# SFTP Explorer

A BigDataTools-style SFTP file manager inside any JetBrains IDE — browse remote servers in a tool
window, open and edit remote files in normal editor tabs (⌘S/Ctrl+S saves back to the server),
drag & drop, rename, delete, download and diff.

It keeps **its own list of servers** (add, edit, remove them here), and it can **import the connection
profiles of the [SFTP Uploader](https://github.com/kvantsovoitau/sftp-uploader) plugin** with one
click of *Import from SFTP Uploader* — a one-time copy of each profile and its stored password. Each
plugin owns its own settings, so either one works alone and neither can corrupt the other.

## How it works

SFTP Explorer depends only on `com.intellij.modules.platform` (so it also loads in PyCharm, WebStorm,
GoLand, …) and never declares a dependency on the uploader plugin:

- **Servers** live in `options/sftpBrowserServers.xml` of the *current IDE product*, written by
  *Add Server* / *Edit Server* or by an import. UI state (start-directory overrides, navigation
  history, size guard) is in `options/sftpExplorer.xml`.
- **Passwords** are in the shared IDE PasswordSafe. This plugin writes its own entries
  (`org.kavo.sftpbrowser.sftp.<serverId>`) and reads only those for its servers, so a password set
  here survives uninstalling the uploader. Nothing is ever written into the uploader's namespace.
- **Import** is a single explicit command: it reads the uploader's `options/sftpUploader.xml`
  (`org.kavo.uploader.creds.<credentialsId>` with a fallback to `org.kavo.uploader.sftp.<profileId>`)
  at that moment, offers the SFTP profiles in a dialog and copies the ticked ones — including the
  password, when one is stored — into the own list. Re-importing is harmless: rows already present
  (same id, or the same host/port/user) are offered as *already imported*.
- Every connection is exposed through a read/write `sftp://` virtual file system. Files open in
  ordinary editor tabs; saving writes the content back to the server.

## Features

- Tool window (**SFTP Explorer**, right stripe) with a lazy tree: groups by folder, one node per
  server, remote directories listed on expand.
- **Add Server… / Edit Server… / Remove Server…** for this plugin's own list, with a
  **Test Connection** button in the dialog; **Import from SFTP Uploader…** for a one-time copy.
- Double-click a file to open it in an editor; ⌘S/`Ctrl+S` uploads it back.
- New folder / new file, rename, delete (with confirmation), download as…, copy path / URL.
- Upload by pasting into the tree or dragging local files onto a directory.
- Move/rename within one server by drag & drop inside the tree.
- *Navigate to Path* dialog with directory completion (Tab accepts the first match).
- *Test Connection* per server; *Set Start Directory* override per server.
- Properties sheet with size, mtime and permission bits.
- Size guard: files larger than the threshold (default 32 MB) open read-only so the IDE never
  buffers a huge remote file for save-back.
- All remote I/O runs on background threads with progress and cancellation — never on the UI thread.

## Opening from another plugin (API)

`SftpExplorerOpenApi` opens a server — and optionally a path on it — in the tool window:

```kotlin
val api = SftpExplorerOpenApi.getInstance()
api.open(
    SftpOpenRequest(
        host = "10.0.0.8", username = "deploy", password = "…", // or SftpOpenRequest.parse("sftp://deploy@10.0.0.8")
        path = "/srv/app/config.yaml",
        openFile = true,                       // false/absent: the file is only selected
    ),
) { outcome -> /* EDT callback: OpenedFile / SelectedFile / OpenedDirectory / … */ }
```

`path` may be a directory (the browser drills into it) or a file (its folder opens; the file is
selected, or opened in an editor when `openFile` is true). When the path does not exist, a
notification is shown and the closest existing parent directory is opened. The endpoint
(host + port + username) identifies a row of the plugin's own server list: an existing row is
reused and its stored password is updated only when the request carries one; an unknown endpoint
creates a new server and stores the password in the IDE PasswordSafe under this plugin's key.

## Requirements

- Any JetBrains IDE based on platform **2023.3 or newer** (`since-build 233`).
- Nothing else. Add your first server with **Add Server…** in the tool window; if the
  [SFTP Uploader](https://github.com/kvantsovoitau/sftp-uploader) is installed in the same IDE
  product, **Import from SFTP Uploader…** brings its servers over in one step.

## Limitations (by design)

- **Configuration is per IDE product.** Each IDE has its own `options/` directory and PasswordSafe
  scope, so servers added in IntelliJ IDEA exist in IntelliJ IDEA only — add or import them again in
  the other IDE.
- **Import is a copy, not a link.** Editing a server here never changes the uploader's settings, and
  editing it in the uploader never changes this list; press *Import* again after uploader-side
  changes you want copied (rows that already exist are skipped, so edit or remove first).
- **Removing a server also deletes its stored password** in this plugin's namespace. Keys owned by
  the uploader are left untouched.
- **Host keys are not verified** (`StrictHostKeyChecking=no`), exactly like the SFTP Uploader.
  ⚠️ This makes the connection vulnerable to a man-in-the-middle attack on networks you do not
  trust. It is a deliberate consistency choice between the two plugins and should be revisited
  together for both.
- Cross-server move/drag is not supported; moves work inside one connection.
- The explorer never writes the uploader's config; manage the uploader's own connections there.
- ⌘S save-back happens through the platform's save pipeline; the upload itself for very small files
  runs fast, but a large file save may briefly block until the transfer finishes (the size guard
  keeps this bounded).

## Development

```bash
./gradlew test              # unit + platform light tests (no network)
./gradlew runIde            # sandbox IDE with this plugin
./gradlew buildPlugin       # distributable zip in build/distributions
```

### Trying it together with the SFTP Uploader

Build the uploader's zip and run the explorer sandbox with both plugins:

```bash
# in the uploader repo:
./gradlew buildPlugin                       # -> build/distributions/uploader-*.zip

# in this repo (uncomment the localPlugin(...) line in build.gradle.kts runIde block):
./gradlew runIde
```

Then configure an SFTP server in *Settings → Tools → SFTP Uploader*, open the **SFTP Explorer**
tool window and press **Import from SFTP Uploader…** — the server (and its password) appears in this
plugin's own list, where you can edit or remove it without touching the uploader.

### Integration tests (real sshd in a container)

Require a running Docker/Podman engine and are NOT part of the default build:

```bash
./gradlew integrationTest
```

The test reuses a local `alpine_rsync_ssh` image if present, otherwise builds one from
`docker/alpine_rsync_ssh/Dockerfile` (root:pass on port 22). Override with
`-PsshImage=...` / `-PsshDockerfile=...`.

## Project layout

```
src/main/kotlin/org/kavo/sftpexplorer/
├── config/        own server list (XML), uploader XML reader, PasswordSafe keys
├── registry/      application service: own connections, secrets, add/edit/remove, import
├── sftp/          jsch client service (pooled sessions, progress, cancellation)
├── vfs/           sftp:// NewVirtualFileSystem (read/write) + path grammar
└── ui/            tool window tree, actions, server dialogs, drag & drop
```

## Releasing

1. Update `CHANGELOG.md` and bump `version` in `gradle.properties`.
2. `./gradlew verifyPlugin buildPlugin`.
3. Upload `build/distributions/scp-explorer-<version>.zip` to
   [JetBrains Marketplace](https://plugins.jetbrains.com/) (or `./gradlew publishPlugin` with
   `JB_MARKETPLACE_TOKEN` set).
