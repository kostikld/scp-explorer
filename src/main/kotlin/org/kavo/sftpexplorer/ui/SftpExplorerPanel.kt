package org.kavo.sftpexplorer.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.treeStructure.Tree
import org.kavo.sftpexplorer.SftpExplorerSettings
import org.kavo.sftpexplorer.SftpNotifications
import org.kavo.sftpexplorer.registry.Connection
import org.kavo.sftpexplorer.registry.SftpConnectionRegistry
import org.kavo.sftpexplorer.sftp.SftpRemoteException
import org.kavo.sftpexplorer.vfs.SftpFileSystem
import org.kavo.sftpexplorer.vfs.SftpPaths
import java.awt.BorderLayout
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.ExpandVetoException
import javax.swing.tree.TreePath
import javax.swing.tree.TreeNode

/**
 * The "SFTP Explorer" tool window content: a connection tree on top of the `sftp://` file system.
 *
 * Every remote call happens on a pooled thread; the tree model is only touched on the EDT.
 */
class SftpExplorerPanel(private val project: Project, private val toolWindow: ToolWindow) :
    JPanel(BorderLayout()), Disposable {

    val fileSystem: SftpFileSystem
        get() = VirtualFileManager.getInstance().getFileSystem(SftpPaths.SCHEME) as SftpFileSystem
    val registry: SftpConnectionRegistry get() = SftpConnectionRegistry.getInstance()
    private val settings: SftpExplorerSettings get() = SftpExplorerSettings.getInstance()

    fun project(): Project = project

    private val rootNode = DefaultMutableTreeNode("SFTP")
    private val treeModel = DefaultTreeModel(rootNode)
    val tree: Tree = Tree(treeModel)
    val actions = SftpExplorerActions(this)

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.cellRenderer = SftpTreeRenderer()
        tree.dragEnabled = true
        tree.transferHandler = SftpTreeTransferHandler(this)
        updateEmptyText()

        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            SftpConnectionRegistry.CHANGED,
            object : SftpConnectionRegistry.Listener {
                override fun connectionsChanged() = refreshConnections()
            },
        )

        tree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: TreeExpansionEvent) {
                val node = event.path.lastPathComponent as? DefaultMutableTreeNode
                when {
                    node is LoadingNode -> throw ExpandVetoException(event)
                    // JTree commits the expansion only after firing this event: reloading the
                    // model from here (loadChildren) makes keyboard/click expansions get lost.
                    // Veto and re-expand outside the event, once the node has children again.
                    node is ConnectionTreeNode && !node.loaded -> {
                        expandAfterLoad(node)
                        throw ExpandVetoException(event)
                    }
                    node is FileNode && node.file.isDirectory && !node.loaded -> {
                        expandAfterLoad(node)
                        throw ExpandVetoException(event)
                    }
                }
            }

            override fun treeWillCollapse(event: TreeExpansionEvent) = Unit
        })

        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val path = tree.getPathForLocation(event.x, event.y) ?: return false
                openNode(path)
                return true
            }
        }.installOn(tree)

        tree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: java.awt.Component, x: Int, y: Int) {
                val path = tree.getPathForLocation(x, y)
                if (path != null) tree.selectionPath = path
                JBPopupFactory.getInstance()
                    .createActionGroupPopup(
                        null,
                        actions.createTreePopup(),
                        SimpleDataContext.getProjectContext(project),
                        JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
                        false,
                    )
                    .show(RelativePoint(comp, Point(x, y)))
            }
        })

        TreeSpeedSearch(tree)
        tree.addTreeSelectionListener { selectionIsFile = selectedNode() is FileNode }
        installKeyboardOpen()
        installKeyboardUp()

        add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
        toolWindow.setTitleActions(actions.toolbarActions())
    }

    // ------------------------------------------------------------------
    // Top level
    // ------------------------------------------------------------------

    /**
     * Re-reads this plugin's server list and rebuilds the top of the tree. The `hasPassword` flag
     * costs one PasswordSafe (Keychain) read per server, so the list is resolved on a pooled thread;
     * only the resulting snapshot is applied on the EDT. An empty list is normal: this never notifies.
     */
    fun refreshConnections() {
        fileSystem.invalidateCaches()
        background("Reload servers") {
            val connections = registry.connections()
            onEdt {
                rebuildTopLevel(connections)
                tree.expandPath(TreePath(rootNode.path))
            }
        }
    }

    private fun rebuildTopLevel(connections: List<Connection>) {
        backToConnectionsView() // a Reload resets a drilled-in view
        pendingExpansion.clear()
        rootNode.removeAllChildren()
        updateEmptyText()
        if (connections.isEmpty()) {
            treeModel.reload()
            return
        }
        val folderNodes = sortedMapOf<String, FolderNode>()
        for (connection in connections.sortedBy { it.profile.name.lowercase() }) {
            val parent: DefaultMutableTreeNode =
                if (connection.profile.folder.isBlank()) rootNode
                else ensureFolderChain(folderNodes, connection.profile.folder)
            parent.add(
                ConnectionTreeNode(
                    connectionId = connection.profile.id,
                    name = connection.profile.name,
                    host = "${connection.profile.host}:${connection.profile.port}",
                    hasPassword = connection.hasPassword,
                )
            )
        }
        treeModel.reload()
    }

    private fun ensureFolderChain(index: MutableMap<String, FolderNode>, folderPath: String): DefaultMutableTreeNode {
        var current: DefaultMutableTreeNode = rootNode
        var prefix = ""
        for (segment in folderPath.split('/').filter { it.isNotBlank() }) {
            prefix = if (prefix.isEmpty()) segment else "$prefix/$segment"
            val parent = current
            current = index.getOrPut(prefix) { FolderNode(prefix).also { parent.add(it) } }
        }
        return current
    }

    /**
     * The message shown instead of a tree, with a link for each way of getting a server in. An empty
     * list is a normal state, so this is all the user sees: no balloon, no instruction to go and
     * configure some other plugin first.
     */
    private fun updateEmptyText() {
        val emptyText = tree.emptyText
        emptyText.clear()
        emptyText.appendLine(NO_SERVERS_HINT)
        emptyText.appendLine("Add a server here, or copy the ones you already have from the SFTP Uploader.")
        emptyText.appendText("Add Server…", SimpleTextAttributes.LINK_ATTRIBUTES) { actions.addServer() }
        emptyText.appendText("   ")
        emptyText.appendText("Import from SFTP Uploader…", SimpleTextAttributes.LINK_ATTRIBUTES) { actions.importServers() }
    }

    // ------------------------------------------------------------------
    // Drilled-in view
    // ------------------------------------------------------------------

    /**
     * The directory currently acting as the tree root; null means the normal connections view.
     * Enter/⌘↓/double-click on a directory (or a server: its start directory) sets it, *Go to
     * Parent* pops back. The connections tree is kept intact underneath, so returning is instant.
     * EDT only.
     */
    private var rootedDir: VirtualFile? = null

    /** Directories drilled out of before [rootedDir], in order; *Go to Parent* pops the last one. */
    private val navStack = ArrayDeque<VirtualFile>()

    /** True while a directory — not the connection list — is the tree root. */
    val isReRooted: Boolean get() = rootedDir != null

    /** The drilled-in directory itself: the action target while the root row is hidden. */
    val rootedDirFile: VirtualFile? get() = rootedDir

    /**
     * Shows [dir] in the browser: inside a drilled-in view it is revealed (and expanded) there,
     * otherwise it becomes the new root — the same effect as double-clicking its row.
     * Entry point for the programmatic API; EDT only.
     */
    fun openDirectoryInBrowser(dir: VirtualFile) {
        val rooted = rootedDir
        if (rooted != null && rooted.path == dir.path) return
        if (rooted != null) {
            val relative = segmentsUnder(SftpPaths.remoteOf(rooted.path), SftpPaths.remoteOf(dir.path))
            if (relative != null) {
                if (relative.isNotEmpty()) {
                    revealFrom(treeModel.root as DefaultMutableTreeNode, rooted.path, relative)
                    (selectedNode() as? FileNode)
                        ?.takeIf { it.file.path == dir.path }
                        ?.let { tree.expandPath(TreePath(it.path)) }
                }
                return
            }
        }
        reRootTo(dir)
    }

    /** Opens a server in the browser: drills into its start directory, like double-clicking its row. */
    fun openServer(connectionId: String) {
        val node = findConnectionNode(connectionId) as? ConnectionTreeNode
        selectConnection(connectionId)
        if (node != null) openConnectionAsRoot(node)
    }

    /** Makes [dir] the new tree root: its children become the top-level rows. */
    private fun reRootTo(dir: VirtualFile) {
        val current = rootedDir
        if (current?.path == dir.path) return
        if (current != null) navStack.addLast(current)
        rootedDir = dir
        val root = FileNode(dir)
        treeModel.setRoot(root)
        loadChildren(root)
        updateContentTitle()
    }

    /** *Go to Parent*: the directory drilled out of last, or the connections view when none is left. */
    fun navigateUp() {
        if (rootedDir == null) return
        val previous = navStack.removeLastOrNull()
        if (previous == null) {
            backToConnectionsView()
            return
        }
        rootedDir = previous
        val root = FileNode(previous)
        treeModel.setRoot(root)
        loadChildren(root)
        updateContentTitle()
    }

    private fun backToConnectionsView() {
        rootedDir = null
        navStack.clear()
        if (treeModel.root !== rootNode) treeModel.setRoot(rootNode)
        updateContentTitle()
    }

    /** The tool window tab shows the drilled-in path; it stays empty in the connections view. */
    private fun updateContentTitle() {
        val content = toolWindow.contentManager.getContent(this) ?: return
        content.displayName = rootedDir?.let { dir ->
            val remote = SftpPaths.remoteOf(dir.path) ?: dir.path
            val serverName = dir.connectionIdOf()?.let { registry.profile(it)?.name }
            if (serverName != null) "$serverName · $remote" else remote
        } ?: ""
    }

    // ------------------------------------------------------------------
    // Lazy loading
    // ------------------------------------------------------------------

    /** Nodes whose expansion was vetoed while loading; the deferred `expandPath` consumes these. EDT only. */
    private val pendingExpansion = mutableSetOf<DefaultMutableTreeNode>()

    /**
     * Starts the lazy load and expands [node] from `invokeLater` — outside the will-expand event
     * the veto came from. Same load-then-expand order the double-click path proved works.
     */
    private fun expandAfterLoad(node: DefaultMutableTreeNode) {
        if (!pendingExpansion.add(node)) return
        loadChildren(node)
        SwingUtilities.invokeLater {
            pendingExpansion.remove(node)
            if (node.parent != null) tree.expandPath(TreePath(node.path))
        }
    }

    fun loadChildren(node: DefaultMutableTreeNode) {
        val connectionId: String?
        val dirFile: VirtualFile?
        when (node) {
            is ConnectionTreeNode -> {
                connectionId = node.connectionId
                node.loaded = true
                dirFile = null // resolved in background: the start dir may need a remote stat
            }
            is FileNode -> {
                connectionId = null
                node.loaded = true
                dirFile = node.file
            }
            else -> return
        }
        node.removeAllChildren()
        node.add(LoadingNode())
        treeModel.reload(node)

        background("Listing") {
            val dir = dirFile ?: run {
                val file = startDirFile(connectionId!!) ?: run {
                    onEdt {
                        node.removeAllChildren()
                        node.add(ErrorNode("Cannot reach the start directory — check the connection and try Refresh."))
                        treeModel.reload(node)
                    }
                    return@background
                }
                file
            }
            val children = try {
                fileSystem.childrenOf(dir as SftpFileSystem.SftpVirtualFile).toList()
            } catch (error: SftpRemoteException) {
                onEdt {
                    node.removeAllChildren()
                    node.add(ErrorNode(error.message ?: "Listing failed"))
                    treeModel.reload(node)
                }
                return@background
            }
            onEdt {
                node.removeAllChildren()
                children.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                    .forEach { child -> node.add(FileNode(child)) }
                if (children.isEmpty()) node.add(EmptyDirNode())
                treeModel.reload(node)
            }
        }
    }

    /** The VirtualFile of a connection's start directory (explorer override, else sshDir, else "/"). */
    fun startDirFile(connectionId: String): VirtualFile? =
        try {
            fileSystem.findFileByPath(SftpPaths.remote(connectionId, startDirOf(connectionId)))
        } catch (error: SftpRemoteException) {
            logger<SftpExplorerPanel>().warn("start dir unreachable", error)
            null
        }

    /** [startDirFile] without the remote stat: the cached node or null. Safe on the EDT. */
    fun startDirFileIfCached(connectionId: String): VirtualFile? =
        fileSystem.findFileByPathIfCached(SftpPaths.remote(connectionId, startDirOf(connectionId)))

    fun startDirOf(connectionId: String): String =
        settings.startDirs[connectionId]?.takeIf { it.isNotBlank() }
            ?: registry.profile(connectionId)?.sshDir?.takeIf { it.isNotBlank() }
            ?: "/"

    // ------------------------------------------------------------------
    // Selection helpers
    // ------------------------------------------------------------------

    fun selectedNode(): DefaultMutableTreeNode? = tree.lastSelectedPathComponent as? DefaultMutableTreeNode

    /**
     * The selected remote file, or the start directory (from the VFS cache only) when a connection
     * node is selected: this runs on the EDT while building popups, so it must never stat remotely.
     */
    fun selectedFile(): VirtualFile? =
        when (val node = selectedNode()) {
            is FileNode -> node.file
            is ConnectionTreeNode -> startDirFileIfCached(node.connectionId)
            else -> null
        }

    fun selectedConnectionId(): String? {
        var node: TreeNode? = selectedNode()
        while (node != null) {
            when (node) {
                is ConnectionTreeNode -> return node.connectionId
                is FileNode -> {
                    val target = SftpPaths.decode(node.file.path)
                    if (target is SftpPaths.Target.Remote) return target.connectionId
                    if (target is SftpPaths.Target.Connection) return target.connectionId
                }
            }
            node = node.parent
        }
        return null
    }

    /** Opens a tree node: files in the editor, directories (and servers) as the new tree root. */
    fun openNode(path: TreePath) {
        when (val node = path.lastPathComponent as? DefaultMutableTreeNode) {
            is FileNode ->
                if (node.file.isDirectory) {
                    // The DoubleClickListener consumes the event before JTree's own expand-on-double-click
                    // can run, so this gesture is ours alone: re-root instead of expand in place.
                    reRootTo(node.file)
                } else {
                    openInEditor(node.file)
                }
            is ConnectionTreeNode -> openConnectionAsRoot(node)
        }
    }

    /**
     * Opens a server's start directory as the new root. Resolving an uncached start dir may need a
     * remote stat, so that happens on a pooled thread; when it is unreachable the node just expands
     * in place and lists there, which surfaces the error.
     */
    private fun openConnectionAsRoot(node: ConnectionTreeNode) {
        startDirFileIfCached(node.connectionId)?.let { reRootTo(it); return }
        val connectionId = node.connectionId
        background("Open") {
            val dir = startDirFile(connectionId)
            onEdt {
                if (rootedDir != null) return@onEdt // the view moved on while resolving (e.g. a Reload)
                if (dir != null) {
                    reRootTo(dir)
                } else {
                    if (!node.loaded) loadChildren(node)
                    tree.expandPath(TreePath(node.path))
                }
            }
        }
    }

    /**
     * Enter and Cmd+Down are globally bound to Open File / Edit Source, which for remote
     * directories do nothing. A component custom shortcut takes precedence over the global actions
     * while the tree has focus, so the keys behave exactly like a double-click: files open in the
     * editor, directories and servers become the new tree root (see [reRootTo]).
     */
    private fun installKeyboardOpen() {
        val open = object : AnAction() {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedNode() is FileNode || selectedNode() is ConnectionTreeNode
            }

            override fun actionPerformed(e: AnActionEvent) {
                tree.selectionPath?.let { openNode(it) }
            }
        }
        open.registerCustomShortcutSet(
            CustomShortcutSet(
                KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), null),
                KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, KeyEvent.META_DOWN_MASK), null),
            ),
            tree,
            this,
        )
    }

    /**
     * ⌘↑ mirrors the re-rooting Enter: *Go to Parent*. The right arrow is deliberately untouched —
     * plain JTree expansion still expands directories in place there.
     */
    private fun installKeyboardUp() {
        actions.upAction.registerCustomShortcutSet(
            CustomShortcutSet(
                KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_UP, KeyEvent.META_DOWN_MASK), null),
            ),
            tree,
            this,
        )
    }

    /**
     * Opens a file in the editor. The platform loads the document inside a read action, where
     * remote I/O and PasswordSafe access are forbidden (SlowOperations), so the bytes are first
     * fetched on a background thread into the file system's content cache; the read action then
     * reads them from cache. A status-bar task shows the wait (it is cancelable: cancelling just
     * skips the open), and a failed fetch notifies the user instead of failing inside the editor.
     */
    fun openInEditor(file: VirtualFile) {
        val node = file as? SftpFileSystem.SftpVirtualFile
        val guardMb = settings.sizeGuardMb
        if (node != null && guardMb > 0 && !file.isDirectory && node.length > guardMb.toLong() * 1024 * 1024) {
            SftpNotifications.warn("'${file.name}' is larger than the ${guardMb} MB edit limit — it opens read-only (no save-back).")
        }
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Opening '${file.name}'", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                try {
                    fileSystem.prefetch(file)
                } catch (error: SftpRemoteException) {
                    onEdt { SftpNotifications.error("Cannot open '${file.name}': ${error.message}") }
                    return
                } catch (error: Exception) {
                    logger<SftpExplorerPanel>().warn("Open '${file.name}' failed", error)
                    onEdt { SftpNotifications.error("Cannot open '${file.name}': ${error.message}") }
                    return
                }
                onEdt { FileEditorManager.getInstance(project).openFile(file, true) }
            }
        })
    }

    /**
     * Reveals an already-resolved file in the tree, attaching the ancestor chain as needed. While
     * drilled in, files under the rooted directory are revealed there; a file outside it resets to
     * the connections view first.
     */
    fun selectAndExpand(file: VirtualFile) {
        SwingUtilities.invokeLater {
            rootedDir?.let { rooted ->
                val relative = segmentsUnder(SftpPaths.remoteOf(rooted.path), SftpPaths.remoteOf(file.path))
                when {
                    relative == null -> backToConnectionsView()
                    relative.isEmpty() -> return@invokeLater // the hidden root itself has no row
                    else -> {
                        revealFrom(treeModel.root as DefaultMutableTreeNode, rooted.path, relative)
                        return@invokeLater
                    }
                }
            }
            val connectionId = when (val target = SftpPaths.decode(file.path)) {
                is SftpPaths.Target.Remote -> target.connectionId
                is SftpPaths.Target.Connection -> target.connectionId
                else -> return@invokeLater
            }
            val connectionNode = findNode { it is ConnectionTreeNode && it.connectionId == connectionId }
                as? ConnectionTreeNode ?: return@invokeLater
            connectionNode.loaded = true
            val segments = (SftpPaths.remoteOf(file.path) ?: "/").split('/').filter { it.isNotBlank() }
            revealFrom(connectionNode, SftpPaths.connectionRoot(connectionId), segments)
        }
    }

    /** Walks [segments] below the node [anchor] (whose VFS path is [anchorPath]) and selects the row. */
    private fun revealFrom(anchor: DefaultMutableTreeNode, anchorPath: String, segments: List<String>) {
        var parent: DefaultMutableTreeNode = anchor
        var prefixPath = anchorPath
        for ((index, segment) in segments.withIndex()) {
            prefixPath = "$prefixPath/$segment"
            val isLast = index == segments.lastIndex
            var child = childByName(parent, segment)
            if (child == null) {
                val childFile = fileSystem.findFileByPath(prefixPath) ?: break
                child = FileNode(childFile)
                parent.add(child)
            }
            if (isLast) {
                treeModel.reload(parent)
                val path = TreePath(child.path)
                tree.expandPath(path.parentPath)
                tree.selectionPath = path
                tree.scrollRowToVisible(tree.getRowForPath(path))
                return
            }
            if (child !is FileNode) break
            parent = child
        }
        treeModel.reload(anchor)
    }

    /** The segments of [fileRemote] below [dirRemote]; null when the file is not at or under it. */
    private fun segmentsUnder(dirRemote: String?, fileRemote: String?): List<String>? {
        if (dirRemote == null || fileRemote == null) return null
        val under = dirRemote.split('/').filter { it.isNotBlank() }
        val parts = fileRemote.split('/').filter { it.isNotBlank() }
        if (parts.size < under.size || parts.take(under.size) != under) return null
        return parts.drop(under.size)
    }

    private fun childByName(node: DefaultMutableTreeNode, name: String): DefaultMutableTreeNode? {
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            val childName = when (child) {
                is FileNode -> child.file.name
                else -> child.userObject as? String
            }
            if (childName == name) return child
        }
        return null
    }

    private fun findNode(match: (DefaultMutableTreeNode) -> Boolean): DefaultMutableTreeNode? =
        findNodeFrom(treeModel.root as DefaultMutableTreeNode, match)

    /**
     * A connection node is also found in the detached connections tree while drilled in, so
     * mutations there keep it fresh for the moment *Go to Parent* swaps it back as model root.
     */
    fun findConnectionNode(connectionId: String): DefaultMutableTreeNode? =
        findNode { it is ConnectionTreeNode && it.connectionId == connectionId }
            ?: (if (treeModel.root !== rootNode)
                findNodeFrom(rootNode) { it is ConnectionTreeNode && it.connectionId == connectionId }
                else null)

    private fun findNodeFrom(root: DefaultMutableTreeNode, match: (DefaultMutableTreeNode) -> Boolean): DefaultMutableTreeNode? {
        val enumeration = object : java.util.Enumeration<DefaultMutableTreeNode> {
            private val stack = ArrayDeque(listOf(root))
            override fun hasMoreElements() = stack.isNotEmpty()
            override fun nextElement(): DefaultMutableTreeNode {
                val node = stack.removeFirst()
                for (i in node.childCount - 1 downTo 0) {
                    (node.getChildAt(i) as? DefaultMutableTreeNode)?.let { stack.addFirst(it) }
                }
                return node
            }
        }
        while (enumeration.hasMoreElements()) {
            val node = enumeration.nextElement()
            if (match(node)) return node
        }
        return null
    }

    fun collapseAll() {
        for (i in tree.rowCount - 1 downTo 0) tree.collapseRow(i)
    }

    // ------------------------------------------------------------------
    // Helpers used by actions
    // ------------------------------------------------------------------

    fun registryHasConnections(): Boolean = registry.hasConnections()

    /** True when a remote file (not a directory/connection) is selected. Read by a BGT action update. */
    @Volatile
    var selectionIsFile: Boolean = false
        private set

    fun singleConnectionIdOrNull(): String? =
        registry.profiles().singleOrNull()?.id

    /** Selects a connection's row (a no-op when it is not in the tree). */
    fun selectConnection(connectionId: String) {
        val node = findConnectionNode(connectionId) ?: return
        val path = TreePath(node.path)
        tree.selectionPath = path
        tree.scrollRowToVisible(tree.getRowForPath(path))
    }

    fun reportError(action: String, error: Exception) {
        logger<SftpExplorerPanel>().warn("$action failed", error)
        onEdt { SftpNotifications.error("$action failed: ${error.message}") }
    }

    /** After create: re-list [dir] and select the new child. */
    fun refreshAfterCreate(dir: VirtualFile, created: VirtualFile) {
        if (dir.path == rootedDir?.path) {
            loadChildren(treeModel.root as DefaultMutableTreeNode)
            selectAndExpand(created)
            return
        }
        val dirNode = findNode { it is FileNode && it.file.path == dir.path } as? FileNode
            ?: (dir as? SftpFileSystem.SftpVirtualFile)?.let { findNode { n -> n is ConnectionTreeNode && startDirFileMatches(n, dir) } as? ConnectionTreeNode }
        when (dirNode) {
            is FileNode -> {
                loadChildren(dirNode)
                selectAndExpand(created)
            }
            is ConnectionTreeNode -> {
                loadChildren(dirNode)
                selectAndExpand(created)
            }
            else -> selectAndExpand(created)
        }
    }

    private fun startDirFileMatches(node: ConnectionTreeNode, file: VirtualFile): Boolean =
        file.path == SftpPaths.connectionRoot(node.connectionId) || file.path == SftpPaths.remote(node.connectionId, startDirOf(node.connectionId))

    /** After rename/move: refresh the affected parents and reveal the node. */
    fun refreshAfterMove(moved: VirtualFile) {
        val connectionId = moved.connectionIdOf()
        if (connectionId != null) {
            (findConnectionNode(connectionId) as? ConnectionTreeNode)?.let { loadChildren(it) }
            if (rootedDir?.connectionIdOf() == connectionId) {
                loadChildren(treeModel.root as DefaultMutableTreeNode)
            }
        }
        selectAndExpand(moved)
    }

    /** Re-list [dir] (a remote directory) if it is currently shown in the tree. */
    fun reloadNodeFor(dir: VirtualFile) {
        val connectionId = dir.connectionIdOf() ?: return
        val node = findNode { it is FileNode && it.file.path == dir.path }
        if (node != null) {
            loadChildren(node)
            return
        }
        val startDir = SftpPaths.remote(connectionId, startDirOf(connectionId))
        if (dir.path == startDir || dir.path == SftpPaths.connectionRoot(connectionId)) {
            (findConnectionNode(connectionId) as? ConnectionTreeNode)?.let { loadChildren(it) }
        }
    }

    private fun VirtualFile.connectionIdOf(): String? =
        when (val target = SftpPaths.decode(path)) {
            is SftpPaths.Target.Remote -> target.connectionId
            is SftpPaths.Target.Connection -> target.connectionId
            else -> null
        }

    /** Re-lists the selected directory/connection and re-stats the selected file. */
    fun refreshSelection() {
        when (val node = selectedNode()) {
            is FileNode -> {
                val file = node.file as SftpFileSystem.SftpVirtualFile
                if (node.file.isDirectory) {
                    fileSystem.invalidateListing(file.filePath)
                    loadChildren(node)
                } else {
                    background("Refresh") { fileSystem.refreshFile(file) }
                }
            }
            is ConnectionTreeNode -> loadChildren(node)
            else -> if (rootedDir != null) loadChildren(treeModel.root as DefaultMutableTreeNode) else refreshAll()
        }
    }

    /** Full reload: drops every cache, re-reads the server list off the EDT, re-lists expanded connections. */
    private fun refreshAll() {
        fileSystem.invalidateCaches()
        background("Reload servers") {
            val connections = registry.connections()
            onEdt {
                rebuildTopLevel(connections)
                connections.forEach { connection ->
                    (findNode { it is ConnectionTreeNode && it.connectionId == connection.profile.id } as? ConnectionTreeNode)
                        ?.let { loadChildren(it) }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Threading helpers
    // ------------------------------------------------------------------

    /** Runs [work] on a pooled thread; exceptions are logged and turned into notifications. */
    fun background(taskName: String, work: () -> Unit) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                work()
            } catch (canceled: com.intellij.openapi.progress.ProcessCanceledException) {
                // expected on cancel
            } catch (error: SftpRemoteException) {
                onEdt { SftpNotifications.error("$taskName failed: ${error.message}") }
            } catch (error: Exception) {
                logger<SftpExplorerPanel>().warn("$taskName failed", error)
                onEdt { SftpNotifications.error("$taskName failed: ${error.message}") }
            }
        }
    }

    fun onEdt(action: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) action()
        else ApplicationManager.getApplication().invokeLater(action)
    }

    override fun dispose() = Unit

    companion object {
        const val NO_SERVERS_HINT = "No SFTP servers yet."
    }
}

/** Placeholder for an empty remote directory row. */
class EmptyDirNode : DefaultMutableTreeNode("(empty)")

/** Placeholder row shown when a directory could not be listed. */
class ErrorNode(message: String) : DefaultMutableTreeNode(message)
