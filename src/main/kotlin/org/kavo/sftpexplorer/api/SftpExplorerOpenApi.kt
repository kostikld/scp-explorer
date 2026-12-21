package org.kavo.sftpexplorer.api

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import org.kavo.sftpexplorer.SftpNotifications
import org.kavo.sftpexplorer.config.SftpBrowserServers
import org.kavo.sftpexplorer.config.SftpServerProfile
import org.kavo.sftpexplorer.registry.SftpConnectionRegistry
import org.kavo.sftpexplorer.sftp.SftpEntry
import org.kavo.sftpexplorer.sftp.SftpRemoteException
import org.kavo.sftpexplorer.ui.SftpExplorerPanel
import org.kavo.sftpexplorer.vfs.ServiceRemoteIo
import org.kavo.sftpexplorer.vfs.SftpFileSystem
import org.kavo.sftpexplorer.vfs.SftpRemoteIo
import org.kavo.sftpexplorer.vfs.SftpPaths
import javax.swing.Timer

/**
 * Programmatic entry point: hand the explorer a server (host/url, user, password) and optionally a
 * remote path, and it opens the tool window, shows that server and reveals the path.
 *
 * ```kotlin
 * val api = SftpExplorerOpenApi.getInstance()
 * api.open(
 *     SftpOpenRequest(
 *         host = "10.0.0.8", username = "deploy", password = "…",
 *         path = "/srv/app/config.yaml",   // file: its directory opens in the browser
 *         openFile = true,                 // and the file itself opens in an editor
 *     ),
 * ) { outcome ->
 *     // callback runs on the EDT with the result
 * }
 *
 * // The same call from a URL (a password never travels in a URL):
 * api.open(SftpOpenRequest.parse("sftp://deploy@10.0.0.8/srv/app/config.yaml")!!)
 * ```
 *
 * Semantics of [SftpOpenRequest.path]:
 * - absent (null) — the server's start directory is opened;
 * - a directory — the browser drills into it;
 * - a file — the containing directory is opened; the file is selected in the tree, or opened in
 *   an editor when [SftpOpenRequest.openFile] is true;
 * - missing — a warning is shown and the closest existing parent directory is opened
 *   (see [SftpOpenOutcome.PathMissingOpenedParent]).
 *
 * The server endpoint (host + port + username) identifies a row of this plugin's own server list:
 * an existing row is reused (its password is updated only when the request carries one), otherwise
 * a new row with a fresh stable id is created and the provided password stored in the IDE
 * PasswordSafe under this plugin's key. Remote resolution runs on a pooled thread; only the
 * tool-window work happens on the EDT.
 */
@Service(Service.Level.APP)
class SftpExplorerOpenApi {

    /** Seam for platform tests: the remote operations used to resolve a path before touching the UI. */
    internal var io: SftpRemoteIo = ServiceRemoteIo()

    /**
     * Opens a server (and optionally a path on it) in the "SFTP Explorer" tool window of [project]
     * — or of any open project when [project] is null. Never blocks: the remote
     * round-trips run in the background and [onOutcome] reports the result on the EDT.
     */
    fun open(request: SftpOpenRequest, project: Project? = null, onOutcome: (SftpOpenOutcome) -> Unit = {}) {
        ApplicationManager.getApplication().invokeLater {
            openOnEdt(request, project, onOutcome)
        }
    }

    // ------------------------------------------------------------------
    // EDT phase: profile, window, panel
    // ------------------------------------------------------------------

    private fun openOnEdt(request: SftpOpenRequest, project: Project?, onOutcome: (SftpOpenOutcome) -> Unit) {
        val registry = SftpConnectionRegistry.getInstance()
        val profile = try {
            resolveOrCreateProfile(request, registry)
        } catch (error: IllegalArgumentException) {
            deliver(onOutcome, SftpOpenOutcome.Failed("", error.message ?: "invalid request"))
            return
        }
        val target = pickProject(project)
        if (target == null) {
            deliver(onOutcome, SftpOpenOutcome.Failed(profile.id, "No open project to show the tool window in"))
            return
        }
        val toolWindow = ToolWindowManager.getInstance(target).getToolWindow(TOOL_WINDOW_ID)
        if (toolWindow == null) {
            deliver(onOutcome, SftpOpenOutcome.Failed(profile.id, "'$TOOL_WINDOW_ID' tool window is not available"))
            return
        }
        toolWindow.activate(Runnable { awaitPanel(toolWindow, profile.id, request, 0, onOutcome) })
    }

    /** The tool window content may be created lazily on first show; retry a few times before giving up. */
    private fun awaitPanel(
        toolWindow: ToolWindow,
        connectionId: String,
        request: SftpOpenRequest,
        attempt: Int,
        onOutcome: (SftpOpenOutcome) -> Unit,
    ) {
        val panel = toolWindow.contentManager.contents
            .mapNotNull { it.component as? SftpExplorerPanel }
            .firstOrNull()
        if (panel != null) {
            awaitConnectionNode(panel, connectionId, NODE_ATTEMPTS, request, onOutcome)
            return
        }
        if (attempt >= PANEL_ATTEMPTS) {
            deliver(onOutcome, SftpOpenOutcome.Failed(connectionId, "'$TOOL_WINDOW_ID' tool window did not initialize"))
            return
        }
        retryLater { awaitPanel(toolWindow, connectionId, request, attempt + 1, onOutcome) }
    }

    /**
     * A created/edited server first has to survive the tree rebuild the change triggers; reveal
     * only once its row exists, so the navigation cannot be wiped out by a rebuild landing later.
     */
    private fun awaitConnectionNode(
        panel: SftpExplorerPanel,
        connectionId: String,
        attemptsLeft: Int,
        request: SftpOpenRequest,
        onOutcome: (SftpOpenOutcome) -> Unit,
    ) {
        if (panel.findConnectionNode(connectionId) != null || attemptsLeft <= 0) {
            navigate(panel, connectionId, request, onOutcome)
            return
        }
        retryLater { awaitConnectionNode(panel, connectionId, attemptsLeft - 1, request, onOutcome) }
    }

    /** One-shot EDT retry; javax.swing.Timer keeps this off the platform's internal Alarm API. */
    private fun retryLater(action: () -> Unit) {
        Timer(RETRY_MS) { action() }.apply { isRepeats = false }.start()
    }

    // ------------------------------------------------------------------
    // Navigation
    // ------------------------------------------------------------------

    private fun navigate(
        panel: SftpExplorerPanel,
        connectionId: String,
        request: SftpOpenRequest,
        onOutcome: (SftpOpenOutcome) -> Unit,
    ) {
        val remote = request.path?.let { SftpPaths.normalizeRemote(it) }?.takeIf { it != "/" }
        if (remote == null) {
            panel.openServer(connectionId)
            deliver(onOutcome, SftpOpenOutcome.ServerOpened(connectionId))
            return
        }
        val fileSystem = panel.fileSystem
        val serverName = SftpConnectionRegistry.getInstance().profile(connectionId)?.name ?: connectionId
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                resolveAndReveal(panel, fileSystem, connectionId, serverName, remote, request.openFile, onOutcome)
            } catch (error: SftpRemoteException) {
                ApplicationManager.getApplication().invokeLater {
                    SftpNotifications.error("Cannot reach $serverName: ${error.message}")
                }
                deliver(onOutcome, SftpOpenOutcome.Failed(connectionId, "Cannot reach $serverName: ${error.message}"))
            }
        }
    }

    private fun resolveAndReveal(
        panel: SftpExplorerPanel,
        fileSystem: SftpFileSystem,
        connectionId: String,
        serverName: String,
        remote: String,
        openFile: Boolean,
        onOutcome: (SftpOpenOutcome) -> Unit,
    ) {
        when (val target = resolveRemoteTarget(io, connectionId, remote)) {
            is RemoteTarget.Present -> {
                val entry = target.entry
                if (entry.isDirectory) {
                    val dir = fileSystem.findFileByPath(SftpPaths.remote(connectionId, entry.path))
                        ?: return fail(connectionId, remote, onOutcome)
                    panel.onEdt { panel.openDirectoryInBrowser(dir) }
                    deliver(onOutcome, SftpOpenOutcome.OpenedDirectory(connectionId, entry.path))
                    return
                }
                val dir = fileSystem.findFileByPath(
                    SftpPaths.remote(connectionId, SftpPaths.remoteParent(entry.path)),
                ) ?: return fail(connectionId, remote, onOutcome)
                val file = fileSystem.findFileByPath(SftpPaths.remote(connectionId, entry.path))
                    ?: return fail(connectionId, remote, onOutcome)
                panel.onEdt {
                    panel.openDirectoryInBrowser(dir)
                    panel.selectAndExpand(file)
                    if (openFile) panel.openInEditor(file)
                }
                deliver(
                    onOutcome,
                    if (openFile) SftpOpenOutcome.OpenedFile(connectionId, entry.path)
                    else SftpOpenOutcome.SelectedFile(connectionId, entry.path),
                )
            }
            is RemoteTarget.Missing -> {
                val parent = target.parent
                if (parent == null) {
                    ApplicationManager.getApplication().invokeLater {
                        SftpNotifications.warn("'$remote' does not exist on $serverName.")
                    }
                    deliver(onOutcome, SftpOpenOutcome.Failed(connectionId, "'$remote' does not exist on $serverName"))
                    return
                }
                val dir = fileSystem.findFileByPath(SftpPaths.remote(connectionId, parent.path))
                if (dir == null) {
                    deliver(onOutcome, SftpOpenOutcome.Failed(connectionId, "'$remote' does not exist on $serverName"))
                    return
                }
                val message = "'$remote' was not found on $serverName — opened the closest existing folder '${parent.path}'."
                panel.onEdt {
                    panel.openDirectoryInBrowser(dir)
                    SftpNotifications.warn(message)
                }
                deliver(onOutcome, SftpOpenOutcome.PathMissingOpenedParent(connectionId, remote, parent.path))
            }
        }
    }

    /** The path resolved remotely but the file system cannot produce a node for it (server removed meanwhile). */
    private fun fail(connectionId: String, remote: String, onOutcome: (SftpOpenOutcome) -> Unit) {
        deliver(onOutcome, SftpOpenOutcome.Failed(connectionId, "Cannot resolve '$remote' in the browser"))
    }

    private fun deliver(onOutcome: (SftpOpenOutcome) -> Unit, outcome: SftpOpenOutcome) {
        ApplicationManager.getApplication().invokeLater { onOutcome(outcome) }
    }

    companion object {
        const val TOOL_WINDOW_ID = "SFTP Explorer"
        const val DEFAULT_PORT = SftpBrowserServers.DEFAULT_PORT

        private const val PANEL_ATTEMPTS = 20
        private const val NODE_ATTEMPTS = 20
        private const val RETRY_MS = 150

        fun getInstance(): SftpExplorerOpenApi =
            ApplicationManager.getApplication().getService(SftpExplorerOpenApi::class.java)

        /** The tool window host: the given project when open, else the first other open project. */
        internal fun pickProject(explicit: Project?): Project? {
            explicit?.takeIf { it.isOpen }?.let { return it }
            return ProjectManager.getInstance().openProjects.firstOrNull { !it.isDefault && it.isOpen }
        }
    }
}

/**
 * What to open: an endpoint plus optional navigation. [host] is a name or IP; a URL is accepted
 * through [parse] (the password is deliberately never taken from a URL).
 *
 * The endpoint identifies a server row of this plugin's list: [password] updates the stored secret
 * only when non-null; a brand-new server gets [serverName] (or `user@host`) as its display name and
 * lives in [folder] in the tree.
 */
data class SftpOpenRequest(
    val host: String,
    val port: Int = SftpExplorerOpenApi.DEFAULT_PORT,
    val username: String = "",
    val password: String? = null,
    val serverName: String? = null,
    val folder: String? = null,
    /** Absolute remote path ("/srv/app/log.txt"); null opens the server without navigating. */
    val path: String? = null,
    /** True: open the file in an editor; false/absent: only select it in the tree. */
    val openFile: Boolean = false,
) {
    companion object {
        /**
         * Parses `sftp://[user@]host[:port][/path]` (the `ssh://` scheme is accepted too, and so is
         * a bare `host`, `[ipv6]:2222` or `user@host`). Null on malformed input or when the URL
         * carries a password (`user:pass@host`), which this API rejects.
         */
        fun parse(url: String): SftpOpenRequest? {
            var rest = url.trim()
            val schemeIndex = rest.indexOf("://")
            if (schemeIndex >= 0) {
                val scheme = rest.substring(0, schemeIndex).lowercase()
                if (scheme != "sftp" && scheme != "ssh") return null
                rest = rest.substring(schemeIndex + 3)
            }
            if (rest.isBlank()) return null
            val slashIndex = rest.indexOf('/')
            val authority = if (slashIndex < 0) rest else rest.substring(0, slashIndex)
            val path = if (slashIndex < 0) null else rest.substring(slashIndex).takeIf { it.isNotBlank() && it != "/" }
            if (authority.isBlank()) return null

            val atIndex = authority.lastIndexOf('@')
            if (atIndex >= 0 && authority.substring(0, atIndex).contains(':')) return null // password in URL
            val user = if (atIndex < 0) "" else java.net.URLDecoder.decode(authority.substring(0, atIndex), "UTF-8")
            var hostPort = if (atIndex < 0) authority else authority.substring(atIndex + 1)
            var port = SftpExplorerOpenApi.DEFAULT_PORT
            if (hostPort.startsWith("[")) { // IPv6 literal, optionally [::1]:2222
                val end = hostPort.indexOf(']')
                if (end < 0) return null
                val tail = hostPort.substring(end + 1)
                if (tail.isNotEmpty()) {
                    if (!tail.startsWith(":")) return null
                    port = tail.substring(1).toPortOrNull() ?: return null
                }
                hostPort = hostPort.substring(1, end)
            } else {
                val colon = hostPort.lastIndexOf(':')
                if (colon >= 0) {
                    port = hostPort.substring(colon + 1).toPortOrNull() ?: return null
                    hostPort = hostPort.substring(0, colon)
                }
            }
            if (hostPort.isBlank()) return null
            return SftpOpenRequest(host = hostPort, port = port, username = user, path = path)
        }

        private fun String.toPortOrNull(): Int? = toIntOrNull()?.takeIf { it in 1..65535 }
    }
}

/** The outcome reported to the caller's callback (on the EDT). */
sealed class SftpOpenOutcome {
    /** The connection id the navigation ran against ("" when the request never got one). */
    abstract val connectionId: String

    /** No path was requested: the server's start directory is shown. */
    data class ServerOpened(override val connectionId: String) : SftpOpenOutcome()

    /** The requested path is a directory and the browser drilled into it. */
    data class OpenedDirectory(override val connectionId: String, val remotePath: String) : SftpOpenOutcome()

    /** The requested path is a file: its directory is open and the file is selected. */
    data class SelectedFile(override val connectionId: String, val remotePath: String) : SftpOpenOutcome()

    /** The requested path is a file and [SftpOpenRequest.openFile] opened it in an editor. */
    data class OpenedFile(override val connectionId: String, val remotePath: String) : SftpOpenOutcome()

    /** The requested path does not exist; its closest existing parent directory was opened instead. */
    data class PathMissingOpenedParent(
        override val connectionId: String,
        val requestedPath: String,
        val openedDirectory: String,
    ) : SftpOpenOutcome()

    /** Nothing was opened; the reason is also surfaced as an error notification. */
    data class Failed(override val connectionId: String, val reason: String) : SftpOpenOutcome()
}

/** The requested path on the server: present, or absent with its closest existing parent. */
internal sealed interface RemoteTarget {
    data class Present(val entry: SftpEntry) : RemoteTarget

    /** [parent] is null when not even "/" could be stated (the server has nothing of this path). */
    data class Missing(val parent: SftpEntry?) : RemoteTarget
}

/**
 * One `stat` for the path; when it is absent, walk up until an existing directory is found.
 * Connection/auth failures propagate as [SftpRemoteException] — they are NOT a missing path.
 */
internal fun resolveRemoteTarget(io: SftpRemoteIo, connectionId: String, rawPath: String): RemoteTarget {
    val path = SftpPaths.normalizeRemote(rawPath)
    io.stat(connectionId, path)?.let { return RemoteTarget.Present(it) }
    var parent = SftpPaths.remoteParent(path)
    while (true) {
        io.stat(connectionId, parent)?.let { return RemoteTarget.Missing(it) }
        if (parent == "/") return RemoteTarget.Missing(null)
        parent = SftpPaths.remoteParent(parent)
    }
}

/**
 * The server row for [request]: the existing one with the same endpoint (host+port, and username
 * when given), or a newly created owned server. A non-null [SftpOpenRequest.password] is stored
 * (PasswordSafe, this plugin's own key); a null one never touches the stored secret.
 */
internal fun resolveOrCreateProfile(request: SftpOpenRequest, registry: SftpConnectionRegistry): SftpServerProfile {
    val host = request.host.trim()
    require(host.isNotEmpty()) { "A host (or an sftp:// URL) is required." }
    val existing = registry.profiles().firstOrNull { profile ->
        profile.host == host && profile.port == request.port &&
            (request.username.isBlank() || profile.username == request.username)
    }
    if (existing != null) {
        return if (request.password != null) registry.save(existing, request.password) else existing
    }
    require(request.username.isNotBlank()) { "A username is required to add a new server for '$host'." }
    val username = request.username.trim()
    val defaultName = if (request.port == SftpExplorerOpenApi.DEFAULT_PORT) {
        "$username@$host"
    } else {
        "$username@$host:${request.port}"
    }
    val profile = SftpServerProfile(
        id = SftpConnectionRegistry.newConnectionId(),
        name = request.serverName?.trim()?.takeIf { it.isNotEmpty() } ?: defaultName,
        folder = request.folder.orEmpty(),
        host = host,
        port = request.port,
        username = username,
        credentialsId = "",
        sshDir = "",
    )
    return registry.save(profile, request.password)
}
