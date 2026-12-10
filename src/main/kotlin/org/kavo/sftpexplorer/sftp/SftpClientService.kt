package org.kavo.sftpexplorer.sftp

import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.Disposable
import com.jcraft.jsch.*
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * All remote I/O of the explorer, on the jsch fork the SFTP Uploader uses (`com.github.mwiede:jsch`).
 *
 * One pooled `Session` per connection, kept alive and reconnected lazily; every operation opens its
 * own `ChannelSftp` because jsch multiplexes channels over one session - the same pattern as the
 * uploader's `SftpUploadService.withChannel`. Host keys are not verified (`StrictHostKeyChecking=no`),
 * consistent with the uploader; see the README warning.
 *
 * Callers must run these methods on a background thread with a progress indicator (never on the EDT)
 * and pass a [checkCanceled] hook so long transfers abort on cancel.
 */
@Service(Service.Level.APP)
class SftpClientService : Disposable {

    private class Pooled(val key: String, val session: Session)

    private val sessions = ConcurrentHashMap<String, Pooled>()
    private val connectLock = Any()

    fun testConnection(address: SftpAddress, password: String?, checkCanceled: () -> Unit = {}) {
        withChannel(address, password, checkCanceled) { channel -> channel.pwd() }
    }

    fun list(address: SftpAddress, password: String?, directory: String): List<SftpEntry> =
        withChannel(address, password) { channel ->
            val entries = mutableListOf<SftpEntry>()
            for (item in channel.ls(directory)) {
                val entry = item as ChannelSftp.LsEntry
                val name = entry.filename.substringAfterLast('/')
                if (name == "." || name == "..") continue
                entries.add(toEntry(joinRemotePath(directory, name), name, entry.attrs))
            }
            entries.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        }

    /** Attributes of one remote path, or null when it does not exist. */
    fun stat(address: SftpAddress, password: String?, path: String): SftpEntry? =
        withChannel(address, password) { channel ->
            try {
                toEntry(path, remoteName(path), channel.stat(path))
            } catch (error: SftpException) {
                if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE || error.id == ChannelSftp.SSH_FX_PERMISSION_DENIED) {
                    null
                } else {
                    throw error.toRemote(path)
                }
            }
        }

    fun download(address: SftpAddress, password: String?, path: String, checkCanceled: () -> Unit = {}): ByteArray =
        withChannel(address, password, checkCanceled) { channel ->
            try {
                channel.get(path).use { input -> checkCancelStream(input, checkCanceled).readAllBytes() }
            } catch (error: SftpException) {
                throw error.toRemote(path)
            }
        }

    fun download(
        address: SftpAddress,
        password: String?,
        path: String,
        destination: OutputStream,
        listener: SftpTransferListener? = null,
        checkCanceled: () -> Unit = {},
    ) {
        withChannel(address, password, checkCanceled) { channel ->
            try {
                val total = try {
                    channel.stat(path).size
                } catch (error: SftpException) {
                    -1L
                }
                channel.get(path).use { input ->
                    val counted = CountingStream(checkCanceled) { transferred ->
                        listener?.transferred(remoteName(path), transferred, total)
                    }
                    checkCancelStream(input, checkCanceled).copyTo(counted.wrapOf(destination), 16 * 1024)
                }
            } catch (error: SftpException) {
                throw error.toRemote(path)
            }
        }
    }

    /**
     * Uploads [content] over [path] (OVERWRITE). With [ensureParents] (default) missing parent
     * directories are created first — the save-back path passes false: it overwrites a file whose
     * parent provably exists, and every parent check is a network round-trip on the (modal) save.
     */
    fun upload(
        address: SftpAddress,
        password: String?,
        path: String,
        content: ByteArray,
        ensureParents: Boolean = true,
        listener: SftpTransferListener? = null,
        checkCanceled: () -> Unit = {},
    ) = withChannel(address, password, checkCanceled) { channel ->
        if (ensureParents) ensureParentDirectories(channel, path)
        val monitor = ProgressMonitor(remoteName(path), content.size.toLong(), listener)
        try {
            channel.put(
                checkCancelStream(ByteArrayInputStream(content), checkCanceled),
                path,
                monitor,
                ChannelSftp.OVERWRITE,
            )
        } catch (error: SftpException) {
            throw error.toRemote(path)
        }
    }

    fun makeDirectory(address: SftpAddress, password: String?, path: String) =
        withChannel(address, password) { channel ->
            try {
                channel.mkdir(path)
            } catch (error: SftpException) {
                throw error.toRemote(path)
            }
        }

    fun removeFile(address: SftpAddress, password: String?, path: String) =
        withChannel(address, password) { channel ->
            try {
                channel.rm(path)
            } catch (error: SftpException) {
                throw error.toRemote(path)
            }
        }

    /** Removes a directory; fails when it still has children, so callers confirm recursively first. */
    fun removeDirectory(address: SftpAddress, password: String?, path: String) =
        withChannel(address, password) { channel ->
            try {
                channel.rmdir(path)
            } catch (error: SftpException) {
                throw error.toRemote(path)
            }
        }

    fun rename(address: SftpAddress, password: String?, from: String, to: String) =
        withChannel(address, password) { channel ->
            try {
                channel.rename(from, to)
            } catch (error: SftpException) {
                throw error.toRemote("$from -> $to")
            }
        }

    /** Drops the pooled session of a connection; the next operation reconnects. */
    fun invalidate(connectionId: String) {
        sessions.remove(connectionId)?.let { pooled -> disconnect(pooled.session) }
    }

    override fun dispose() {
        sessions.keys.toList().forEach { invalidate(it) }
    }

    // ------------------------------------------------------------------
    // Session and channel plumbing
    // ------------------------------------------------------------------

    private fun <T> withChannel(
        address: SftpAddress,
        password: String?,
        checkCanceled: () -> Unit = {},
        action: (ChannelSftp) -> T,
    ): T {
        val session = try {
            acquireSession(address, password)
        } catch (error: JSchException) {
            invalidate(address.id)
            throw SftpConnectionException(
                "Cannot reach ${address.username}@${address.host}:${address.port}: ${error.message}",
                error,
            )
        }
        var channel: ChannelSftp? = null
        try {
            checkCanceled()
            channel = session.openChannel("sftp") as ChannelSftp
            channel.connect(CONNECT_TIMEOUT_MS)
            return action(channel)
        } catch (error: JSchException) {
            invalidate(address.id)
            throw SftpConnectionException("Cannot reach ${address.username}@${address.host}:${address.port}: ${error.message}", error)
        } catch (error: RuntimeException) {
            // Includes ProcessCanceledException from checkCanceled hooks: keep the session usable.
            throw error
        } finally {
            if (channel?.isConnected == true) channel.disconnect()
        }
    }

    private fun acquireSession(address: SftpAddress, password: String?): Session {
        val key = sessionKey(address, password)
        while (true) {
            val pooled = sessions[address.id]
            if (pooled != null && pooled.key == key && pooled.session.isConnected) return pooled.session

            synchronized(connectLock) {
                val current = sessions[address.id]
                if (current != null && current.key == key && current.session.isConnected) return current.session
                // Stale (dead session or changed credentials): drop it and reconnect.
                if (current != null) {
                    sessions.remove(address.id, current)
                    disconnect(current.session)
                }
                val session = JSch().getSession(address.username, address.host, address.port)
                if (password != null) session.setPassword(password.toByteArray(Charsets.UTF_8))
                // Same behavior as the uploader; see the README for the security note.
                session.setConfig("StrictHostKeyChecking", "no")
                // Keep long-lived sessions (tool window stays open) from timing out on idle.
                session.setServerAliveInterval(SERVER_ALIVE_INTERVAL_MS)
                session.connect(CONNECT_TIMEOUT_MS)
                sessions[address.id] = Pooled(key, session)
                return session
            }
        }
    }

    private fun sessionKey(address: SftpAddress, password: String?): String =
        "${address.host}:${address.port}:${address.username}:${password?.hashCode() ?: "key-auth"}"

    private fun ensureParentDirectories(channel: ChannelSftp, path: String) {
        val parent = remoteParent(path)
        if (parent == "/" || parent.isEmpty()) return
        try {
            if (channel.stat(parent).isDir) return // the common case: one round-trip, not a cd per segment
        } catch (error: SftpException) {
            // Missing parent: fall through and create the chain below.
        }
        channel.cd("/")
        for (segment in parent.split('/').filter { it.isNotBlank() }) {
            if (segment == "." || segment == "..") throw SftpRemoteException("Invalid remote path: $path")
            try {
                channel.cd(segment)
            } catch (error: SftpException) {
                if (error.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw error.toRemote(path)
                channel.mkdir(segment)
                channel.cd(segment)
            }
        }
    }

    private fun toEntry(path: String, name: String, attrs: SftpATTRS): SftpEntry =
        SftpEntry(
            name = name,
            path = path,
            isDirectory = attrs.isDir,
            size = attrs.size,
            lastModified = attrs.mTime.toLong() * 1000L,
            permissions = attrs.permissions and 0xFFF,
        )

    private fun disconnect(session: Session) {
        try {
            if (session.isConnected) session.disconnect()
        } catch (error: RuntimeException) {
            logger<SftpClientService>().debug("disconnect failed", error)
        }
    }

    private fun SftpException.toRemote(path: String): SftpRemoteException =
        SftpRemoteException("SFTP operation failed for '$path' (code $id): $message", this)

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val SERVER_ALIVE_INTERVAL_MS = 30_000
    }
}

/** Aborts the stream (and therefore the transfer) when the enclosing progress gets canceled. */
private fun checkCancelStream(stream: InputStream, checkCanceled: () -> Unit): InputStream =
    object : FilterInputStream(stream) {
        override fun read(): Int {
            checkCanceled()
            return super.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkCanceled()
            return super.read(b, off, len)
        }
    }

private class CountingStream(
    private val checkCanceled: () -> Unit,
    private val onProgress: (Long) -> Unit,
) {
    private var count = 0L

    fun wrapOf(target: OutputStream): OutputStream =
        object : OutputStream() {
            override fun write(b: Int) {
                checkCanceled()
                target.write(b)
                count += 1
                onProgress(count)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                checkCanceled()
                target.write(b, off, len)
                count += len
                onProgress(count)
            }

            override fun flush() = target.flush()

            override fun close() {
                target.flush()
                target.close()
            }
        }
}

/** jsch progress callback: reports to [listener]; cancellation happens in the checked streams. */
private class ProgressMonitor(
    private val fileName: String,
    totalHint: Long,
    private val listener: SftpTransferListener?,
) : SftpProgressMonitor {
    private var transferred = 0L
    private var lastReported = 0L
    private var total = totalHint

    override fun init(type: Int, src: String?, dest: String?, max: Long) {
        if (max > 0) total = max
    }

    override fun count(delta: Long): Boolean {
        transferred += delta
        // Report at coarse intervals to keep the indicator cheap.
        if (transferred - lastReported >= 64 * 1024 || (total > 0 && transferred >= total)) {
            lastReported = transferred
            listener?.transferred(fileName, transferred, total)
        }
        return true
    }

    override fun end() {
        listener?.transferred(fileName, transferred, total)
    }
}
