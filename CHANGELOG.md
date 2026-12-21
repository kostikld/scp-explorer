<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# SFTP Explorer Changelog

## [Unreleased]

### Added

- **Programmatic open API** (`org.kavo.sftpexplorer.api.SftpExplorerOpenApi`): other plugins or
  scripts can hand the explorer a server (host/IP or `sftp://` URL, username, optional password)
  plus an optional absolute remote path and an `openFile` flag. The tool window opens showing that
  server; a directory path is drilled into, a file path opens its folder and selects the file (or
  opens it in an editor when `openFile` is true), and a missing path shows a notification and opens
  the closest existing parent directory instead. The endpoint identifies a row of the plugin's own
  server list: an existing server is reused (password updated only when one is provided), otherwise
  a new one is created and its password stored in the IDE PasswordSafe under this plugin's key.
- **Drill-in navigation**: Enter, ⌘↓ or a double-click on a directory in the SFTP Explorer tree now
  opens it as the new tree root (a server node opens its start directory). The right arrow and the
  expander triangles keep expanding in place as before. *Go to Parent* (toolbar button, ⌘↑, also in
  the context menu) walks back through the opened directories to the server list, and while drilled
  in the tool window tab shows `<server> · <path>` and right-clicking the background targets the
  open directory with New Folder / New File / Paste.

### Fixed

- Opening a remote file no longer logs `Non-cancelable slow operations are prohibited inside read
  action`: the editor's content load runs inside a platform read action, and resolving the server
  password from the PasswordSafe (plus the download itself) is not allowed there. The file's bytes
  are now fetched on a pooled thread before the editor tab opens and served from a content cache
  (valid while the remote size/mtime are unchanged); any remote call that still starts under a
  read lock is moved to a pooled thread.
- **Autosave never uploads**: the IDE's autosave (on frame deactivation, after idle) used to write
  changed `sftp://` documents back to the server behind the user's back. Remote documents are now
  saved only on an explicit save (⌘S / Save All); a vetoed autosave leaves the document dirty in
  the editor, so the edits are kept for the next manual save.
- Save-back is snappier on high-latency servers: ⌘S no longer walks `cd`-per-path-segment to make
  sure the parent directory exists (an overwrite already implies it does, and for new files one
  `stat` replaces the walk), on top of the content cache above removing the whole re-download the
  platform used to do per save just to check whether the file changed.
- **Editing lag fixed**: every document change makes the IDE recompute effective code-style
  settings, and the EditorConfig machinery walks the edited file's ancestor directories inside a
  read action (`findChild(".editorconfig")`). With the listing cache, that turned into a remote
  `ls` inside the read action every 5 s — the UI then waited on the network for every pending
  write action (multi-second freezes visible while typing, see the `threadDumps-freeze-*` reports).
  Listings are now never fetched while a caller holds the read lock: a stale cached listing is
  served immediately and refetched on a pooled thread; `findChild` answers straight from the
  cached listing; `refresh()` keeps listings warm instead of cold-starting them; saving/reload
  refetch the invalidated directory eagerly in the background; and opening a file pre-warms the
  listings of its ancestors.
- Opening a remote file now shows a cancelable status-bar task while the bytes are being fetched,
  instead of the tab silently appearing late (cancelling just skips the open).
- Opening a file and then browsing (or reloading the tree) no longer breaks the editor: listing any
  ancestor directory marked every deeper cached file invalid, which made open editors read-only and
  flooded the log with `Invalid file: sftp:///…` from the platform's PSI lookup. A directory listing
  now only invalidates its direct children, and a vanished directory's removal still invalidates its
  whole subtree. A Reload likewise no longer invalidates files open in editors.
- The first expansion of a not-yet-loaded directory now works from the keyboard too (right arrow /
  expander click), not only from the mouse: the lazy listing reloaded the model inside the
  will-expand event, where JTree discards the pending expansion. The load now happens outside that
  event.
- Unloaded directories now show an expander and open with the right arrow or an expander click
  from the start: with no children yet JTree treated them as leaves, so the arrow never even
  attempted an expansion.

## [1.0.0]

### Added

- **SFTP Explorer tool window** (right stripe): a lazy tree of your SFTP servers, grouped by folder,
  with one node per server starting at its start directory.
- **Read/write `sftp://` file system**: browse remote servers, open files in normal editor tabs, and
  ⌘S/`Ctrl+S` writes them back to the server.
- **Own server list** (`options/sftpBrowserServers.xml`): *Add Server…*, *Edit Server…* and
  *Remove Server…* right in the tree, with a *Test Connection* button in the dialog. Passwords go to
  the IDE PasswordSafe under this plugin's own keys, so nothing else can overwrite them.
- **Import from SFTP Uploader**: a one-time copy of the servers (and stored passwords) of the
  [SFTP Uploader](https://github.com/kvantsovoitau/sftp-uploader) plugin, read from
  `options/sftpUploader.xml` by its known format — no plugin dependency, so it loads in any JetBrains
  IDE from 2023.3. Nothing is merged or linked: each plugin keeps its own settings and each works
  alone, and an already-imported server is recognised on the next import instead of duplicated.
- File operations in the tree: new folder / new file, rename, delete (with confirmation),
  download as…, copy path / URL.
- Upload by pasting local files into the tree or dragging them onto a directory; move/rename by
  dragging within one server.
- **Navigate to Path** with directory completion (Tab accepts the first match).
- **Test Connection** and per-server **Set Start Directory**.
- **Properties** sheet with size, modification time and permission bits.
- **Size guard** (default 32 MB): larger files open read-only so the IDE never buffers a huge
  remote file for save-back.
- All remote I/O runs on background threads with progress and cancellation.
- Unit tests for the own server list and its XML round trip, the uploader-config reader, secret
  resolution and import, the connection registry and the `sftp://` path grammar; a platform light test
  drives the whole file system against an in-memory server; container integration tests
  (`./gradlew integrationTest`) exercise a real sshd.
