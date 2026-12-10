package org.kavo.sftpexplorer.vfs

/**
 * Path grammar of the `sftp://` file system:
 *
 * ```
 * /                     the virtual root
 * /sftp                 the pseudo folder holding one node per connection
 * /sftp/{connectionId}  a connection node (the remote "/" of that server)
 * /sftp/{connectionId}/var/log/app.log  remote absolute path "/var/log/app.log"
 * ```
 *
 * `connectionId` is the id of a server in this plugin's own list, so tree paths stay stable when a
 * server is edited (only removing one changes the path space).
 */
object SftpPaths {

    const val SCHEME = "sftp"
    const val ROOT = "/"
    const val CONNECTIONS_DIR = "/sftp"

    /** "/sftp" is a literal path segment, so a connection id can never collide with it. */
    fun connectionRoot(connectionId: String): String = "$CONNECTIONS_DIR/$connectionId"

    fun remote(connectionId: String, remotePath: String): String {
        val normalized = if (remotePath == "/" || remotePath.isEmpty()) "" else remotePath.removeSuffix("/")
        return connectionRoot(connectionId) + normalized
    }

    sealed interface Target {
        object Root : Target
        object Connections : Target
        data class Connection(val connectionId: String) : Target
        /** [remotePath] is an absolute path on the server ("/" for the connection node itself). */
        data class Remote(val connectionId: String, val remotePath: String) : Target
    }

    /** Parses an fs path; null when the path does not belong to this file system. */
    fun decode(path: String): Target? {
        if (path == ROOT) return Target.Root
        if (path == CONNECTIONS_DIR) return Target.Connections
        if (!path.startsWith("$CONNECTIONS_DIR/")) return null
        val rest = path.removePrefix("$CONNECTIONS_DIR/")
        val slash = rest.indexOf('/')
        if (slash < 0) {
            return if (rest.isEmpty()) null else Target.Connection(rest)
        }
        val connectionId = rest.substring(0, slash)
        if (connectionId.isEmpty()) return null
        // "/sftp/id/" and "/sftp/id/." are the connection node itself, keep one canonical spelling.
        val remotePath = normalizeRemote(rest.substring(slash))
        return if (remotePath == "/") Target.Connection(connectionId) else Target.Remote(connectionId, remotePath)
    }

    /** Collapses duplicate and trailing slashes; the result starts with "/" ("/" for empty). */
    fun normalizeRemote(path: String): String {
        val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
        return if (segments.isEmpty()) "/" else segments.joinToString("/", prefix = "/")
    }

    fun remoteParent(remotePath: String): String {
        val normalized = normalizeRemote(remotePath)
        val index = normalized.lastIndexOf('/')
        return if (index <= 0) "/" else normalized.substring(0, index)
    }

    fun remoteName(remotePath: String): String {
        val normalized = normalizeRemote(remotePath)
        return normalized.substringAfterLast('/')
    }

    /**
     * The remote path a file system path maps to, for any node under a connection
     * (the connection node itself maps to "/"). Null for the root/connections nodes.
     */
    fun remoteOf(path: String): String? =
        when (val target = decode(path)) {
            is Target.Remote -> target.remotePath
            is Target.Connection -> "/"
            else -> null
        }
}
