package org.kavo.sftpexplorer.vfs

import org.kavo.sftpexplorer.config.SftpServerProfile
import org.kavo.sftpexplorer.registry.Connection
import org.kavo.sftpexplorer.registry.SftpConnectionRegistry
import org.kavo.sftpexplorer.sftp.SftpEntry
import org.kavo.sftpexplorer.sftp.SftpRemoteException
import org.kavo.sftpexplorer.sftp.SftpClientService
import org.kavo.sftpexplorer.sftp.toAddress
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException

private fun client(): SftpClientService = ApplicationManager.getApplication().service()

/**
 * Remote operations used by [SftpFileSystem], looked up by connection id. A seam so platform
 * tests can hand the file system an in-memory implementation instead of jsch.
 */
interface SftpRemoteIo {
    fun list(connectionId: String, directory: String): List<SftpEntry>

    fun stat(connectionId: String, path: String): SftpEntry?

    fun download(connectionId: String, path: String): ByteArray

    fun upload(connectionId: String, path: String, content: ByteArray, ensureParents: Boolean = true)

    fun makeDirectory(connectionId: String, path: String)

    fun removeFile(connectionId: String, path: String)

    fun removeDirectory(connectionId: String, path: String)

    fun rename(connectionId: String, from: String, to: String)

    fun invalidate(connectionId: String)
}

/** The connections the file system exposes under `/sftp`. */
interface ConnectionSource {
    fun connections(): List<Connection>

    /** Profiles without resolving secrets — enough to build path nodes; used by every hot path. */
    fun profiles(): List<SftpServerProfile> = connections().map { it.profile }

    fun password(connection: Connection): String?
}

/** Production wiring: this plugin's own connection list, resolved per call. */
class RegistryConnectionSource : ConnectionSource {
    override fun connections(): List<Connection> = SftpConnectionRegistry.getInstance().connections()

    override fun profiles(): List<SftpServerProfile> = SftpConnectionRegistry.getInstance().profiles()

    override fun password(connection: Connection): String? =
        SftpConnectionRegistry.getInstance().password(connection)
}

/** Production wiring: every call resolves the connection's live secret and delegates to [SftpClientService]. */
class ServiceRemoteIo : SftpRemoteIo {

    /** Profile + live secret: exactly one PasswordSafe access set per remote operation. */
    private fun address(connectionId: String): Pair<SftpServerProfile, String?> {
        val registry = SftpConnectionRegistry.getInstance()
        val profile = registry.profile(connectionId)
            ?: throw SftpRemoteException("Unknown connection: $connectionId (removed from SFTP Explorer?)")
        return profile to registry.password(profile)
    }

    /**
     * Remote work — and the PasswordSafe access in [address] — must not run on a thread holding
     * the read lock: the platform's editor-content load runs `contentsToByteArray` inside a read
     * action, where PasswordSafe asserts (SlowOperations) and a jsch transfer would starve pending
     * write actions. When called under a read lock, run on a pooled thread and wait for it; the
     * caller's read lock is reentrant per thread, so it keeps working while we block on the result.
     * Inside a write action (the save path) there is no alternative and no assertion — run inline.
     */
    private fun <T> fromReadLock(work: () -> T): T {
        val app = ApplicationManager.getApplication()
        if (app == null || app.isWriteAccessAllowed() || !app.isReadAccessAllowed()) return work()
        val future = app.executeOnPooledThread(Callable { work() })
        return try {
            future.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProcessCanceledException(e)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    override fun list(connectionId: String, directory: String): List<SftpEntry> = fromReadLock {
        val (profile, password) = address(connectionId)
        client().list(profile.toAddress(), password, directory)
    }

    override fun stat(connectionId: String, path: String): SftpEntry? = fromReadLock {
        val (profile, password) = address(connectionId)
        client().stat(profile.toAddress(), password, path)
    }

    override fun download(connectionId: String, path: String): ByteArray = fromReadLock {
        val (profile, password) = address(connectionId)
        client().download(profile.toAddress(), password, path)
    }

    override fun upload(connectionId: String, path: String, content: ByteArray, ensureParents: Boolean) = fromReadLock {
        val (profile, password) = address(connectionId)
        client().upload(profile.toAddress(), password, path, content, ensureParents)
    }

    override fun makeDirectory(connectionId: String, path: String) = fromReadLock {
        val (profile, password) = address(connectionId)
        client().makeDirectory(profile.toAddress(), password, path)
    }

    override fun removeFile(connectionId: String, path: String) = fromReadLock {
        val (profile, password) = address(connectionId)
        client().removeFile(profile.toAddress(), password, path)
    }

    override fun removeDirectory(connectionId: String, path: String) = fromReadLock {
        val (profile, password) = address(connectionId)
        client().removeDirectory(profile.toAddress(), password, path)
    }

    override fun rename(connectionId: String, from: String, to: String) = fromReadLock {
        val (profile, password) = address(connectionId)
        client().rename(profile.toAddress(), password, from, to)
    }

    override fun invalidate(connectionId: String) = fromReadLock {
        client().invalidate(connectionId)
    }
}
