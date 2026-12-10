package org.kavo.sftpexplorer.vfs

import org.kavo.sftpexplorer.config.SftpServerProfile
import org.kavo.sftpexplorer.registry.Connection
import org.kavo.sftpexplorer.sftp.SftpEntry
import org.kavo.sftpexplorer.sftp.SftpRemoteException
import org.kavo.sftpexplorer.sftp.remoteName
import org.kavo.sftpexplorer.sftp.remoteParent
import java.util.concurrent.atomic.AtomicInteger

/**
 * An in-memory SFTP server implementing the file system's I/O seam, so platform tests can cover
 * [SftpFileSystem] end to end without a network. [ioCalls] counts remote operations for the
 * "refresh must not touch the network" and caching assertions.
 */
class FakeRemoteServer(
    val connection: Connection = Connection(
        SftpServerProfile("dev", "Dev Server", "", "localhost", 22, "root", "", "/"),
        hasPassword = true,
    ),
) : SftpRemoteIo, ConnectionSource {

    val ioCalls = AtomicInteger(0)
    val downloadCalls = AtomicInteger(0)
    private val files = sortedMapOf<String, ByteArray>()
    private val dirs = sortedSetOf("/")

    fun seed(path: String, content: String) = seedBytes(path, content.toByteArray())

    fun seedBytes(path: String, content: ByteArray) {
        ensureParents(path)
        files[path] = content
    }

    fun seedDir(path: String) {
        ensureParents(path)
        dirs += path
    }

    fun content(path: String): String? = files[path]?.decodeToString()
    fun exists(path: String): Boolean = files.containsKey(path) || dirs.contains(path)

    private fun ensureParents(path: String) {
        var parent = remoteParent(path)
        while (parent != "/") {
            dirs += parent
            parent = remoteParent(parent)
        }
    }

    private fun entry(path: String, isDirectory: Boolean, size: Long) = SftpEntry(
        name = remoteName(path),
        path = path,
        isDirectory = isDirectory,
        size = size,
        lastModified = FIXED_TIME,
        permissions = if (isDirectory) DIR_MODE else FILE_MODE,
    )

    // --- SftpRemoteIo -------------------------------------------------

    override fun list(connectionId: String, directory: String): List<SftpEntry> {
        checkCalls(connectionId)
        require(exists(directory)) { "no such directory: $directory" }
        val children = (files.keys + dirs)
            .filter { it != directory && remoteParent(it) == directory }
            .map { path -> entry(path, dirs.contains(path), files[path]?.size?.toLong() ?: 0L) }
        return children.sortedWith(compareBy({ !it.isDirectory }, { it.name }))
    }

    override fun stat(connectionId: String, path: String): SftpEntry? {
        checkCalls(connectionId)
        return when {
            path == "/" || dirs.contains(path) -> entry(path, isDirectory = true, size = 0)
            files.containsKey(path) -> entry(path, isDirectory = false, size = files[path]!!.size.toLong())
            else -> null
        }
    }

    override fun download(connectionId: String, path: String): ByteArray {
        checkCalls(connectionId)
        downloadCalls.incrementAndGet()
        return files[path] ?: throw SftpRemoteException("no such file: $path")
    }

    override fun upload(connectionId: String, path: String, content: ByteArray, ensureParents: Boolean) {
        checkCalls(connectionId)
        dirs.remove(path)
        ensureParents(path)
        files[path] = content.copyOf()
    }

    override fun makeDirectory(connectionId: String, path: String) {
        checkCalls(connectionId)
        if (files.containsKey(path)) throw SftpRemoteException("file exists: $path")
        ensureParents(path)
        dirs += path
    }

    override fun removeFile(connectionId: String, path: String) {
        checkCalls(connectionId)
        files.remove(path) ?: throw SftpRemoteException("no such file: $path")
    }

    override fun removeDirectory(connectionId: String, path: String) {
        checkCalls(connectionId)
        val prefix = "$path/"
        if (files.keys.any { it.startsWith(prefix) } || dirs.any { it.startsWith(prefix) }) {
            throw SftpRemoteException("directory not empty: $path")
        }
        dirs.remove(path) ?: throw SftpRemoteException("no such directory: $path")
    }

    override fun rename(connectionId: String, from: String, to: String) {
        checkCalls(connectionId)
        if (!exists(from)) throw SftpRemoteException("no such path: $from")
        if (exists(to)) throw SftpRemoteException("target exists: $to")
        ensureParents(to)
        if (dirs.contains(from)) {
            val subDirs = dirs.filter { it.startsWith("$from/") }.toSet()
            val subFiles = files.filterKeys { it.startsWith("$from/") }.toMap()
            dirs -= (setOf(from) + subDirs)
            subFiles.keys.forEach { files.remove(it) }
            dirs += subDirs.map { to + it.removePrefix(from) }
            subFiles.forEach { (path, content) -> files[to + path.removePrefix(from)] = content }
        } else {
            files[to] = files.remove(from)!!
        }
    }

    override fun invalidate(connectionId: String) = Unit

    // --- ConnectionSource ----------------------------------------------

    override fun connections(): List<Connection> = listOf(connection)

    override fun password(connection: Connection): String = "fake-secret"

    private fun checkCalls(connectionId: String) {
        ioCalls.incrementAndGet()
        require(connectionId == this.connection.profile.id) { "unknown connection: $connectionId" }
    }

    companion object {
        const val FIXED_TIME = 1_700_000_000_000L
        const val FILE_MODE = 0x1A4  // 0644
        const val DIR_MODE = 0x1ED   // 0755
    }
}
