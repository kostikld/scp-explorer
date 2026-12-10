package org.kavo.sftpexplorer.vfs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.io.FileAttributes
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.NewVirtualFileSystem
import org.kavo.sftpexplorer.SftpExplorerSettings
import org.kavo.sftpexplorer.sftp.SftpEntry
import org.kavo.sftpexplorer.sftp.SftpRemoteException
import org.kavo.sftpexplorer.sftp.joinRemotePath
import org.kavo.sftpexplorer.sftp.remoteName
import org.kavo.sftpexplorer.sftp.remoteParent
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The `sftp://` file system: a read-write view of the servers in this plugin's own connection list.
 *
 * Path space (see [SftpPaths]): `/` -> `/sftp` -> one node per connection -> remote absolute paths.
 * Nothing is persisted in the VFS snapshot: every node is a live [SftpVirtualFile] backed by
 * directory listings cached with a short TTL, invalidated by writes and TTL expiry. File contents
 * are cached too (valid while size/mtime are unchanged) because the platform reads them inside a
 * read action, which remote I/O must not run in — see [contentsToByteArray]. Stale-but-cached
 * listings are served (and refetched in the background) to exactly the same kind of callers.
 *
 * Remote calls can block; the file system never does remote I/O from `refresh()` (the platform
 * calls it on the EDT on every frame activation). Tool-window browsing and our actions run the
 * calls on background threads with progress indicators.
 *
 * This file system deliberately fires no `VFileEvent`s: the 2023.3 event pipeline
 * (`RefreshQueue.processEvents`) applies every event to the persistent VFS snapshot, which
 * requires platform-internal `VirtualFileWithId` objects — a non-persistent custom file system
 * breaks it. Instead, every operation keeps the in-memory caches consistent and the tool window
 * updates itself explicitly; editors stay in sync through modification stamps and `refresh()`
 * (the same contract BigDataTools uses for its remote file system).
 */
class SftpFileSystem @JvmOverloads constructor(
    private val injectedConnections: ConnectionSource? = null,
    private val injectedIo: SftpRemoteIo? = null,
) : NewVirtualFileSystem() {

    enum class Kind { ROOT, CONNECTIONS, CONNECTION, REMOTE }

    /** Resolved per call so platform tests can swap fakes onto the EP-registered instance. */
    private val connections: ConnectionSource
        get() = injectedConnections ?: testConnections ?: RegistryConnectionSource()
    private val io: SftpRemoteIo
        get() = injectedIo ?: testIo ?: ServiceRemoteIo()

    private class Listing(val entries: List<SftpEntry>, val fetchedAt: Long)

    /** Bytes fetched for a path, valid while the file's size and mtime are unchanged. */
    private class CachedContent(val bytes: ByteArray, val size: Long, val lastModified: Long)

    private val files = ConcurrentHashMap<String, SftpVirtualFile>()
    private val listings = ConcurrentHashMap<String, Listing>()
    private val contents = ConcurrentHashMap<String, CachedContent>()

    private val rootNode by lazy { SftpVirtualFile(Kind.ROOT, "SFTP", SftpPaths.ROOT, null, null, null) }
    private val connectionsNode by lazy {
        SftpVirtualFile(Kind.CONNECTIONS, "SFTP Servers", SftpPaths.CONNECTIONS_DIR, rootNode, null, null)
    }

    override fun getProtocol(): String = SftpPaths.SCHEME

    override fun isReadOnly(): Boolean = false

    override fun getRank(): Int = 0

    override fun isCaseSensitive(): Boolean = true

    // ------------------------------------------------------------------
    // Path resolution
    // ------------------------------------------------------------------

    override fun normalize(path: String): String {
        val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
        return if (segments.isEmpty()) "/" else segments.joinToString("/", prefix = "/")
    }

    override fun extractRootPath(normalizedPath: String): String = "/"

    override fun findFileByPathIfCached(path: String): VirtualFile? {
        val normalized = normalize(path)
        when (SftpPaths.decode(normalized)) {
            SftpPaths.Target.Root -> return rootNode.takeIf { it.isValid }
            SftpPaths.Target.Connections -> return connectionsNode.takeIf { it.isValid }
            else -> Unit
        }
        return files[normalized]?.takeIf { it.isValid }
    }

    override fun findFileByPath(path: String): VirtualFile? = findFileByPathInternal(normalize(path))

    private fun findFileByPathInternal(path: String): SftpVirtualFile? {
        (findFileByPathIfCached(path) as? SftpVirtualFile)?.let { return it }
        return when (val target = SftpPaths.decode(path)) {
            SftpPaths.Target.Root -> rootNode
            SftpPaths.Target.Connections -> connectionsNode
            is SftpPaths.Target.Connection -> createConnectionNode(target.connectionId)
            is SftpPaths.Target.Remote -> createRemoteFile(target.connectionId, target.remotePath)
            null -> null
        }
    }

    private fun createConnectionNode(connectionId: String): SftpVirtualFile? {
        val profile = connections.profiles().firstOrNull { it.id == connectionId } ?: return null
        val path = SftpPaths.connectionRoot(connectionId)
        files[path]?.takeIf { it.isValid }?.let { return it }
        return SftpVirtualFile(Kind.CONNECTION, profile.name, path, connectionsNode, connectionId, "/")
            .also { files[path] = it }
    }

    /**
     * Resolves a remote path: cached node, or a fresh `stat`. Ancestors resolve lazily via
     * [SftpVirtualFile.getParent], so a single deep stat suffices here.
     */
    private fun createRemoteFile(connectionId: String, remotePath: String): SftpVirtualFile? {
        if (connections.profiles().none { it.id == connectionId }) return null
        val path = SftpPaths.remote(connectionId, remotePath)
        files[path]?.takeIf { it.isValid }?.let { return it }
        val entry = try {
            io.stat(connectionId, remotePath)
        } catch (error: SftpRemoteException) {
            logger<SftpFileSystem>().debug("stat failed for $path", error)
            return null
        } ?: return null
        return putRemoteFile(connectionId, entry)
    }

    private fun putRemoteFile(connectionId: String, entry: SftpEntry): SftpVirtualFile {
        val path = SftpPaths.remote(connectionId, entry.path)
        files[path]?.takeIf { it.isValid }?.let { cached ->
            cached.updateEntry(entry)
            return cached
        }
        val parentRemote = remoteParent(entry.path)
        val parent = if (parentRemote == "/") {
            createConnectionNode(connectionId)
        } else {
            findFileByPathInternal(SftpPaths.remote(connectionId, parentRemote))
        }
        return SftpVirtualFile(Kind.REMOTE, entry.name, path, parent, connectionId, entry.path, entry)
            .also { files[path] = it }
    }

    // ------------------------------------------------------------------
    // Children and attributes
    // ------------------------------------------------------------------

    internal fun childrenOf(file: SftpVirtualFile): Array<VirtualFile> {
        val children: List<VirtualFile> = when (file.kind) {
            Kind.ROOT -> listOf(connectionsNode)
            Kind.CONNECTIONS -> connections.profiles().mapNotNull { createConnectionNode(it.id) }
            Kind.CONNECTION -> remoteChildren(file.connectionId!!, "/")
            Kind.REMOTE ->
                if (file.isDirectory) remoteChildren(file.connectionId!!, file.remotePath!!) else emptyList()
        }
        return children.toTypedArray()
    }

    private fun remoteChildren(connectionId: String, remoteDir: String): List<SftpVirtualFile> {
        val dirPath = SftpPaths.remote(connectionId, remoteDir)
        val entries = listingOf(connectionId, remoteDir) ?: return emptyList()
        val children = entries.map { entry -> putRemoteFile(connectionId, entry) }
        // Drop cached direct children that vanished on the server. Deeper cached nodes must be left
        // alone: a vanished directory is itself a missing direct child, and markInvalidTree() covers
        // its subtree. Sweeping every descendant here would invalidate open editors every time an
        // ancestor is merely listed, which the platform then reports as "Invalid file" (and makes
        // the editor read-only).
        val livePaths = children.map { it.filePath }.toSet()
        val prefix = "$dirPath/"
        files.keys.filter {
            it.startsWith(prefix) && it.indexOf('/', prefix.length) < 0 && it !in livePaths
        }.forEach { stale ->
            files.remove(stale)?.markInvalidTree()
        }
        return children
    }

    private fun listingOf(connectionId: String, remoteDir: String): List<SftpEntry>? {
        val dirPath = SftpPaths.remote(connectionId, remoteDir)
        val cached = listings[dirPath]
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.fetchedAt < LISTING_TTL_MS) return cached.entries
        // A caller holding the read lock must never wait on a remote LIST: the platform probes
        // cached tree nodes on every document change (code-style / EditorConfig walk the ancestors
        // with findChild), and a LIST round-trip inside their read action stalls every pending
        // write action — the UI freezes for the network. Serve the stale listing and refetch
        // from a pooled thread instead.
        val app = ApplicationManager.getApplication()
        if (cached != null && app != null && app.isReadAccessAllowed() && !app.isWriteAccessAllowed()) {
            scheduleListingRefresh(connectionId, remoteDir, dirPath)
            return cached.entries
        }
        return try {
            val entries = io.list(connectionId, remoteDir)
            listings[dirPath] = Listing(entries, now)
            entries
        } catch (error: Exception) {
            logger<SftpFileSystem>().debug("listing $dirPath failed", error)
            // Serve the stale listing rather than failing the whole directory.
            cached?.entries
        }
    }

    /** Paths whose background refetch is in flight; keeps a per-keystroke walk from stampeding. */
    private val refreshingListings = ConcurrentHashMap.newKeySet<String>()

    private fun scheduleListingRefresh(connectionId: String, remoteDir: String, dirPath: String) {
        if (!refreshingListings.add(dirPath)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                listings[dirPath] = Listing(io.list(connectionId, remoteDir), System.currentTimeMillis())
            } catch (error: Exception) {
                logger<SftpFileSystem>().debug("background listing refresh $dirPath failed", error)
            } finally {
                refreshingListings.remove(dirPath)
            }
        }
    }

    override fun list(file: VirtualFile): Array<String> =
        (file as? SftpVirtualFile)?.let { node -> childrenOf(node).map { child -> child.name }.toTypedArray() }
            ?: emptyArray()

    override fun exists(file: VirtualFile): Boolean = file.isValid && file.fileSystem == this

    override fun isDirectory(file: VirtualFile): Boolean = file.isDirectory

    override fun getTimeStamp(file: VirtualFile): Long =
        (file as? SftpVirtualFile)?.entryOrNull()?.lastModified ?: 0L

    override fun getLength(file: VirtualFile): Long =
        (file as? SftpVirtualFile)?.entryOrNull()?.size ?: 0L

    override fun setTimeStamp(file: VirtualFile, timeStamp: Long) = Unit // remote mtime is not modifiable

    override fun isWritable(file: VirtualFile): Boolean =
        (file as? SftpVirtualFile)?.writable() ?: false

    override fun setWritable(file: VirtualFile, writableFlag: Boolean) = Unit // permissions editing is out of scope

    override fun getAttributes(file: VirtualFile): FileAttributes? {
        val node = file as? SftpVirtualFile ?: return null
        if (!node.isValid) return null
        val entry = node.entryOrNull()
        if (node.kind == Kind.REMOTE && entry == null) return null
        return FileAttributes(
            node.isDirectory,
            false,
            false,
            false,
            entry?.size ?: 0L,
            entry?.lastModified ?: 0L,
            node.writable(),
        )
    }

    override fun hasChildren(file: VirtualFile): Boolean =
        (file as? SftpVirtualFile)?.isDirectory == true

    // ------------------------------------------------------------------
    // Contents
    // ------------------------------------------------------------------

    /**
     * The platform loads editor text inside a read action, where remote I/O must not run; so the
     * bytes come from [contents] when they match the file's current size/mtime, and a cold miss is
     * downloaded by [SftpRemoteIo], which parks such calls on a pooled thread ([ServiceRemoteIo]
     * read-lock guard). The tool window calls [prefetch] before opening a file, so in practice the
     * read action always hits this cache.
     */
    override fun contentsToByteArray(file: VirtualFile): ByteArray {
        val node = file as SftpVirtualFile
        val entry = node.entryOrNull() ?: return ByteArray(0)
        if (node.kind != Kind.REMOTE || entry.isDirectory) return ByteArray(0)
        ProgressManager.checkCanceled()
        val cached = contents[node.filePath]
        if (cached != null && cached.size == entry.size && cached.lastModified == entry.lastModified) return cached.bytes
        return downloadIntoCache(node, entry)
    }

    /**
     * Warms the content cache from a background thread before the editor opens the file, so the
     * platform's read-action content load is a pure cache hit (no remote call, no PasswordSafe).
     * The ancestor directories are listed along the way: after the first document change the
     * platform walks them (EditorConfig/code-style probes) inside a read action, and those probes
     * must never meet a cold directory that would force a blocking round-trip.
     */
    fun prefetch(file: VirtualFile) {
        val node = file as? SftpVirtualFile ?: return
        val entry = node.entryOrNull() ?: return
        if (node.kind != Kind.REMOTE || entry.isDirectory) return
        var parent: SftpVirtualFile? = node.parentFile
        while (parent != null) {
            val connection = parent.connectionId
            if (connection != null && (parent.kind == Kind.CONNECTION || (parent.kind == Kind.REMOTE && parent.isDirectory))) {
                listingOf(connection, if (parent.kind == Kind.CONNECTION) "/" else parent.remotePath!!)
            }
            parent = parent.parentFile
        }
        val cached = contents[node.filePath]
        if (cached != null && cached.size == entry.size && cached.lastModified == entry.lastModified) return
        ProgressManager.checkCanceled()
        downloadIntoCache(node, entry)
    }

    private fun downloadIntoCache(node: SftpVirtualFile, entry: SftpEntry): ByteArray {
        val bytes = io.download(node.connectionId!!, node.remotePath!!)
        contents[node.filePath] = CachedContent(bytes, entry.size, entry.lastModified)
        return bytes
    }

    override fun getInputStream(file: VirtualFile): InputStream =
        ByteArrayInputStream(contentsToByteArray(file))

    /**
     * Save-back and drag&drop upload: bytes are buffered and `put` when the stream closes
     * (⌘S writes through `LoadTextUtil.write` this way); the new modification stamp makes
     * editors and our tree pick the change up on the next access.
     */
    override fun getOutputStream(file: VirtualFile, requestor: Any?, newModificationStamp: Long, newTimeStamp: Long): OutputStream {
        val node = file as SftpVirtualFile
        if (node.kind != Kind.REMOTE || !node.writable()) {
            throw IOException("Not writable: ${node.filePath}")
        }
        return node.uploadStream()
    }

    // ------------------------------------------------------------------
    // Structural operations
    // ------------------------------------------------------------------

    override fun createChildFile(requestor: Any?, vDir: VirtualFile, fileName: String): VirtualFile {
        val parent = requireDir(vDir, fileName)
        validateName(fileName)
        val connectionId = parent.connectionId!!
        val remote = joinRemotePath(parent.remotePath ?: "/", fileName)
        io.upload(connectionId, remote, ByteArray(0))
        val entry = SftpEntry(fileName, remote, isDirectory = false, size = 0, lastModified = System.currentTimeMillis(), permissions = 0x1A4)
        val child = putRemoteFile(connectionId, entry)
        invalidateListing(SftpPaths.remote(connectionId, parent.remotePath ?: "/"))
        return child
    }

    override fun createChildDirectory(requestor: Any?, vDir: VirtualFile, dirName: String): VirtualFile {
        val parent = requireDir(vDir, dirName)
        validateName(dirName)
        val connectionId = parent.connectionId!!
        val remote = joinRemotePath(parent.remotePath ?: "/", dirName)
        io.makeDirectory(connectionId, remote)
        val entry = SftpEntry(dirName, remote, isDirectory = true, size = 0, lastModified = System.currentTimeMillis(), permissions = 0x1ED)
        val child = putRemoteFile(connectionId, entry)
        invalidateListing(SftpPaths.remote(connectionId, parent.remotePath ?: "/"))
        return child
    }

    override fun deleteFile(requestor: Any?, file: VirtualFile) {
        val node = file as SftpVirtualFile
        if (node.kind != Kind.REMOTE) throw IOException("Cannot delete the connection or root nodes: ${node.filePath}")
        ProgressManager.checkCanceled()
        val parentListing = node.filePath.substringBeforeLast('/')
        deleteTree(node)
        node.markInvalidTree()
        files.remove(node.filePath, node)
        invalidateListing(parentListing)
    }

    /** Deletes depth-first so directories are empty by the time rmdir reaches them. */
    private fun deleteTree(node: SftpVirtualFile) {
        ProgressManager.checkCanceled()
        val connectionId = node.connectionId!!
        val remote = node.remotePath!!
        if (node.isDirectory) {
            listingOf(connectionId, remote)?.forEach { childEntry ->
                findFileByPathInternal(SftpPaths.remote(connectionId, childEntry.path))?.let { deleteTree(it) }
            }
            io.removeDirectory(connectionId, remote)
        } else {
            io.removeFile(connectionId, remote)
        }
    }

    override fun moveFile(requestor: Any?, file: VirtualFile, newParent: VirtualFile) {
        val node = file as SftpVirtualFile
        val target = newParent as SftpVirtualFile
        if (node.kind != Kind.REMOTE) throw IOException("Cannot move the connection or root nodes: ${node.filePath}")
        if (target.kind != Kind.CONNECTION && !(target.kind == Kind.REMOTE && target.isDirectory)) {
            throw IOException("Target is not a directory: ${target.filePath}")
        }
        if (target.connectionId != node.connectionId) {
            throw IOException("Cross-connection moves are not supported")
        }
        val connectionId = node.connectionId!!
        val oldRemote = node.remotePath!!
        val targetRemote = joinRemotePath(target.remotePath ?: "/", node.fileName)
        if (targetRemote == oldRemote) return
        io.rename(connectionId, oldRemote, targetRemote)
        val oldParentListing = SftpPaths.remote(connectionId, remoteParent(oldRemote))
        applyMoved(node, target, node.fileName)
        invalidateListing(oldParentListing)
    }

    override fun renameFile(requestor: Any?, file: VirtualFile, newName: String) {
        val node = file as SftpVirtualFile
        if (node.kind != Kind.REMOTE) throw IOException("Cannot rename the connection or root nodes: ${node.filePath}")
        validateName(newName)
        val connectionId = node.connectionId!!
        val oldRemote = node.remotePath!!
        val parentRemote = remoteParent(oldRemote)
        io.rename(connectionId, oldRemote, joinRemotePath(parentRemote, newName))
        val parent = node.parentFile ?: throw IOException("Orphaned node ${node.filePath}")
        applyMoved(node, parent, newName)
        invalidateListing(SftpPaths.remote(connectionId, parentRemote))
    }

    /** Rewires the cached node (and cached descendants) in place after a remote rename/move. */
    private fun applyMoved(node: SftpVirtualFile, newParent: SftpVirtualFile, newName: String) {
        val oldPath = node.filePath
        val oldRemote = node.remotePath!!
        val parentPath = newParent.filePath
        val newPath = if (parentPath == "/") "/$newName" else "$parentPath/$newName"
        val newRemote = joinRemotePath(newParent.remotePath ?: "/", newName)
        val oldPrefix = "$oldPath/"

        files.remove(oldPath, node)
        node.relocate(newParent, newName, newPath, newRemote)
        files[newPath] = node
        invalidateListing(oldPath)

        // Re-key cached descendants so paths of open subtrees and their parents keep working.
        val descendants = files.keys.filter { it.startsWith(oldPrefix) }.mapNotNull { files.remove(it) }
        descendants.forEach { stale ->
            stale.shiftPath(newPath, newRemote, oldRemote, oldPrefix)
            files[stale.filePath] = stale
        }
        descendants.forEach { stale ->
            stale.resetParent()
        }
    }

    override fun copyFile(requestor: Any?, file: VirtualFile, newParent: VirtualFile, copyName: String): VirtualFile {
        val source = file as SftpVirtualFile
        if (source.kind != Kind.REMOTE || source.isDirectory) {
            throw IOException("Only files can be copied: ${source.filePath}")
        }
        val target = newParent as SftpVirtualFile
        if (target.connectionId != source.connectionId) throw IOException("Cross-connection copies are not supported")
        ProgressManager.checkCanceled()
        val content = io.download(source.connectionId!!, source.remotePath!!)
        return createChildFile(requestor, target, copyName).also { created ->
            created.getOutputStream(null, -1, -1).use { it.write(content) }
        }
    }

    // ------------------------------------------------------------------
    // Refresh
    // ------------------------------------------------------------------

    /**
     * The platform calls this on the EDT (frame activation, VFS sync). Remote I/O is deliberately
     * avoided; and the listing cache is deliberately kept warm: clearing it here would make the
     * next tree probe — the code-style/EditorConfig machinery walks cached ancestors after every
     * document change — re-LIST every directory, freezing the UI behind read actions again.
     * Listings expire on their TTL and are refetched lazily by the next actual access; *Reload*
     * ([invalidateCaches]) is the explicit cold-start.
     */
    override fun refresh(asynchronous: Boolean) = Unit

    override fun refreshAndFindFileByPath(path: String): VirtualFile? {
        val normalized = normalize(path)
        invalidateListing(normalized.substringBeforeLast('/'))
        return findFileByPathInternal(normalized)
    }

    /**
     * Drops the listing cache of one directory (fs path) so the next access refetches it, and
     * eagerly refetches on a pooled thread: the platform's read-action probes must find at least
     * a stale cached listing, never a cold directory that forces a blocking round-trip.
     */
    internal fun invalidateListing(dirPath: String) {
        val wasCached = listings.remove(dirPath) != null
        if (!wasCached) return
        when (val target = SftpPaths.decode(dirPath)) {
            is SftpPaths.Target.Remote -> scheduleListingRefresh(target.connectionId, target.remotePath, dirPath)
            is SftpPaths.Target.Connection -> scheduleListingRefresh(target.connectionId, "/", dirPath)
            else -> Unit
        }
    }

    /**
     * Reload / tree refresh: drops everything cached; the next access re-reads the server. Node
     * instances are dropped from the map but deliberately NOT invalidated — editors hold their
     * nodes across a Reload, and an invalid file makes them read-only and trips platform
     * "Invalid file" errors. A detached node keeps serving (and updating its own entry) fine.
     */
    fun invalidateCaches() {
        listings.clear()
        files.clear()
        contents.clear()
    }

    /** Test seam: age every cached listing past its TTL (keeps it, so the stale-serving path runs). */
    internal fun expireListingsForTest() {
        listings.keys.toList().forEach { key -> listings[key]?.let { listings[key] = Listing(it.entries, 0L) } }
    }

    /** Re-stats one file; invalidates it when the remote copy vanished, updates the entry when it changed. */
    internal fun refreshFile(file: SftpVirtualFile) {
        invalidateListing(file.filePath)
        if (file.kind != Kind.REMOTE) return
        val old = file.entryOrNull()
        val fresh = try {
            io.stat(file.connectionId!!, file.remotePath!!)
        } catch (error: SftpRemoteException) {
            logger<SftpFileSystem>().debug("refresh failed for ${file.filePath}", error)
            return
        }
        when {
            fresh == null && old != null -> {
                file.markInvalidTree()
                files.remove(file.filePath, file)
            }
            fresh != null && (old == null || old.lastModified != fresh.lastModified || old.size != fresh.size) -> {
                file.updateEntry(fresh)
            }
            fresh != null -> file.updateEntry(fresh)
        }
    }

    private fun requireDir(vDir: VirtualFile, forName: String): SftpVirtualFile {
        val dir = vDir as? SftpVirtualFile ?: throw IOException("Foreign file: ${vDir.javaClass.name}")
        if (!dir.isValid) throw IOException("Stale directory: ${dir.filePath}")
        if (dir.connectionId == null || !dir.isDirectory) {
            throw IOException("Cannot create '$forName' here: ${dir.filePath}")
        }
        return dir
    }

    private fun validateName(name: String) {
        if (name.isEmpty() || name.contains('/') || name == "." || name == "..") {
            throw IOException("Invalid file name: $name")
        }
    }

    companion object {
        private const val LISTING_TTL_MS = 5_000L

        /** Platform-test seam: fakes picked up by the EP-registered instance on every call. */
        @Volatile
        internal var testConnections: ConnectionSource? = null

        @Volatile
        internal var testIo: SftpRemoteIo? = null
    }

    // ------------------------------------------------------------------
    // The virtual files
    // ------------------------------------------------------------------

    inner class SftpVirtualFile(
        val kind: Kind,
        name: String,
        path: String,
        parent: SftpVirtualFile?,
        connectionId: String?,
        remotePath: String?,
        entry: SftpEntry? = null,
    ) : VirtualFile() {

        @Volatile var fileName: String = name
            private set
        @Volatile var filePath: String = path
            private set
        @Volatile var parentFile: SftpVirtualFile? = parent
            private set
        val connectionId: String? = connectionId
        @Volatile var remotePath: String? = remotePath
            private set
        @Volatile private var entry: SftpEntry? = entry
        @Volatile private var valid: Boolean = true
        @Volatile private var modStamp: Long = System.nanoTime()

        override fun getName(): String = fileName

        override fun getFileSystem(): NewVirtualFileSystem = this@SftpFileSystem

        override fun getPath(): String = filePath

        override fun getParent(): VirtualFile? = parentFile

        override fun getChildren(): Array<VirtualFile>? =
            if (isDirectory) childrenOf(this) else null

        /**
         * Direct lookup against the cached listing instead of the default list-all-children scan:
         * the platform's code-style/EditorConfig machinery probes cached ancestors
         * (`findChild(".editorconfig")`) on every document change, and materializing a whole
         * remote directory for one name lookup must not happen there, let alone re-LIST it.
         * Falls back to the normal listing only when this directory was never listed.
         */
        override fun findChild(name: String): VirtualFile? {
            val connection = connectionId
            val listed = connection != null && (kind == Kind.CONNECTION || (kind == Kind.REMOTE && isDirectory))
            if (listed) {
                val listing = listings[filePath]
                if (listing != null) {
                    val entry = listing.entries.firstOrNull { it.name == name } ?: return null
                    return putRemoteFile(connection, entry)
                }
            }
            return super.findChild(name)
        }

        override fun isDirectory(): Boolean =
            if (kind == Kind.REMOTE) entry?.isDirectory ?: true else true

        override fun isValid(): Boolean = valid

        override fun isWritable(): Boolean = writable()

        override fun getModificationStamp(): Long = modStamp

        fun entryOrNull(): SftpEntry? = entry

        /** True while the size guard does not force the file read-only. */
        fun writable(): Boolean {
            if (!valid) return false
            if (kind != Kind.REMOTE) return true
            val current = entry ?: return false
            if (current.isDirectory) return true
            val guardMb = SftpExplorerSettings.getInstance().sizeGuardMb
            return guardMb <= 0 || current.size <= guardMb.toLong() * 1024L * 1024L
        }

        fun updateEntry(fresh: SftpEntry) {
            entry = fresh
        }

        fun markInvalidTree() {
            valid = false
            contents.remove(filePath)
            val prefix = "$filePath/"
            files.keys.filter { it.startsWith(prefix) }.forEach { files.remove(it)?.let { stale -> contents.remove(stale.filePath); stale.valid = false } }
        }

        fun relocate(newParent: SftpVirtualFile, newName: String, newPath: String, newRemote: String) {
            contents.remove(filePath)
            parentFile = newParent
            fileName = newName
            filePath = newPath
            remotePath = newRemote
            entry = entry?.copy(name = newName, path = newRemote)
        }

        /** After an ancestor moved: shift this node's path/remote by the moved prefix. */
        internal fun shiftPath(newAncestorPath: String, newAncestorRemote: String, oldAncestorRemote: String, oldPrefix: String) {
            val relative = filePath.removePrefix(oldPrefix)
            contents.remove(filePath)
            filePath = "$newAncestorPath/$relative"
            remotePath?.let { remote ->
                if (remote.startsWith(oldAncestorRemote)) {
                    val newRemote = newAncestorRemote + remote.removePrefix(oldAncestorRemote)
                    remotePath = newRemote
                    entry = entry?.copy(path = newRemote, name = remoteName(newRemote))
                }
            }
            fileName = filePath.substringAfterLast('/')
        }

        /** Re-points the parent reference at the re-keyed parent. */
        internal fun resetParent() {
            val parentPath = filePath.substringBeforeLast('/')
            parentFile = findFileByPathInternal(parentPath)
        }

        internal fun uploadStream(): OutputStream =
            object : ByteArrayOutputStream(8 * 1024) {
                override fun close() {
                    super.close()
                    ProgressManager.checkCanceled()
                    val connection = this@SftpVirtualFile.connectionId!!
                    val remote = this@SftpVirtualFile.remotePath!!
                    val bytes = toByteArray()
                    // The file already exists remotely (save-back or a stream on a just-created
                    // node), so its parent provably exists: skip the per-save parent stat.
                    io.upload(connection, remote, bytes, ensureParents = false)
                    entry = try {
                        io.stat(connection, remote)
                            ?: entry?.copy(size = bytes.size.toLong(), lastModified = System.currentTimeMillis())
                    } catch (error: SftpRemoteException) {
                        entry?.copy(size = bytes.size.toLong(), lastModified = System.currentTimeMillis())
                    }
                    contents[filePath] = CachedContent(bytes, bytes.size.toLong(), getTimeStamp())
                    modStamp = System.nanoTime()
                    invalidateListing(SftpPaths.remote(connection, remoteParent(remote)))
                }
            }

        override fun getOutputStream(requestor: Any?, newModificationStamp: Long, newTimeStamp: Long): OutputStream =
            this@SftpFileSystem.getOutputStream(this, requestor, newModificationStamp, newTimeStamp)

        override fun contentsToByteArray(): ByteArray = this@SftpFileSystem.contentsToByteArray(this)

        override fun getInputStream(): InputStream = this@SftpFileSystem.getInputStream(this)

        override fun getTimeStamp(): Long = entry?.lastModified ?: 0L

        override fun getLength(): Long = entry?.size ?: 0L

        override fun refresh(asynchronous: Boolean, recursive: Boolean, postRunnable: Runnable?) {
            if (!asynchronous) {
                refreshFile(this)
                postRunnable?.run()
                return
            }
            ApplicationManager.getApplication().executeOnPooledThread {
                refreshFile(this)
                postRunnable?.let { ApplicationManager.getApplication().invokeLater(it) }
            }
        }

        override fun toString(): String = "${SftpPaths.SCHEME}://$filePath"
    }
}
