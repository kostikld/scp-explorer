package org.kavo.sftpexplorer.sftp

import org.kavo.sftpexplorer.config.SftpServerProfile
import java.io.IOException

/** Everything needed to open a session, without the secret (passed separately, always live). */
data class SftpAddress(
    val id: String,
    val host: String,
    val port: Int,
    val username: String,
)

fun SftpServerProfile.toAddress(): SftpAddress = SftpAddress(id, host, port, username)

/** One remote file or directory, as `ls`/`stat` report it. */
data class SftpEntry(
    val name: String,
    /** Absolute remote path with '/' separators. */
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    /** Modification time in epoch millis. */
    val lastModified: Long,
    /** POSIX permission bits (the low 12 mode bits). */
    val permissions: Int,
)

/** Remote I/O failed (path missing, permission denied, ...). */
open class SftpRemoteException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The connection could not be established or dropped; pooled sessions are invalidated on it. */
class SftpConnectionException(message: String, cause: Throwable? = null) : SftpRemoteException(message, cause)

/** Progress of a get/put: [total] is -1 when the server did not report a size. */
fun interface SftpTransferListener {
    fun transferred(fileName: String, transferredBytes: Long, totalBytes: Long)
}

fun joinRemotePath(directory: String, name: String): String =
    if (directory == "/" || directory.isEmpty()) "/$name" else "$directory/$name"

fun remoteParent(path: String): String {
    val index = path.lastIndexOf('/')
    return if (index <= 0) "/" else path.substring(0, index)
}

fun remoteName(path: String): String {
    val index = path.lastIndexOf('/')
    return if (index < 0) path else path.substring(index + 1)
}
