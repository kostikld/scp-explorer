package org.kavo.sftpexplorer.registry

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.util.messages.Topic
import org.kavo.sftpexplorer.SftpExplorerSettings
import org.kavo.sftpexplorer.config.SecretsResolver
import org.kavo.sftpexplorer.config.ServerStore
import org.kavo.sftpexplorer.config.SftpBrowserServers
import org.kavo.sftpexplorer.config.SftpServerProfile

/** One configured server as the explorer sees it, with the secret resolved on demand. */
data class Connection(
    val profile: SftpServerProfile,
    val hasPassword: Boolean,
)

/** What an import run did, so the UI can report it without re-reading anything. */
data class ImportSummary(
    /** Names of the servers added to this plugin's own list. */
    val imported: List<String> = emptyList(),
    /** Names of the uploader profiles that are already in the list (same id, or same host/port/user). */
    val alreadyPresent: List<String> = emptyList(),
    /** Reasons for profiles that could not be imported. */
    val skipped: List<String> = emptyList(),
    /** How many imported servers got a copied password; the rest need one in *Edit Server*. */
    val secretsCopied: Int = 0,
)

/**
 * The explorer's connection list: this plugin's own servers, read from [SftpBrowserServers] and
 * resolved against the PasswordSafe. The SFTP Uploader is not part of the read path at all - its
 * profiles only get here through [importFrom], called by *Import from SFTP Uploader*.
 *
 * The list is read live (no snapshot, no reload): an added or edited server shows up as soon as the
 * dialog is closed. Every change is announced on [CHANGED] so the tool window can rebuild and the
 * file system can drop its caches.
 */
@Service(Service.Level.APP)
class SftpConnectionRegistry {

    /** Overridable for tests; defaults to this plugin's own persisted list. */
    internal var store: ServerStore? = null

    /** Overridable for tests; defaults to the application PasswordSafe. */
    internal var passwordLookup: (String) -> String? = SecretsResolver.passwordSafeLookup

    /** Overridable for tests; defaults to the application PasswordSafe. */
    internal var passwordWriter: (String, String?) -> Unit = SecretsResolver.passwordSafeWriter

    /** Overridable for tests; drops the per-connection UI state (the start-directory override). */
    internal var connectionForgotten: (String) -> Unit = { id ->
        SftpExplorerSettings.getInstance().startDirs.remove(id)
    }

    private fun store(): ServerStore = store ?: SftpBrowserServers.getInstance()

    /**
     * The list with the `hasPassword` flag resolved - each call reads the PasswordSafe per server,
     * so callers on the EDT must run it on a background thread (the tool window does).
     */
    fun connections(): List<Connection> =
        store().read().map { profile ->
            Connection(profile, SecretsResolver.passwordFor(profile, passwordLookup) != null)
        }

    fun connection(connectionId: String): Connection? =
        store().read().firstOrNull { it.id == connectionId }?.let { profile ->
            Connection(profile, SecretsResolver.passwordFor(profile, passwordLookup) != null)
        }

    /** The stored profile without touching the PasswordSafe: for UI reads and the remote-I/O hot path. */
    fun profile(connectionId: String): SftpServerProfile? =
        store().read().firstOrNull { it.id == connectionId }

    /** Same, for every server: an in-memory config read, safe on the EDT. */
    fun profiles(): List<SftpServerProfile> = store().read()

    /** The live secret for a profile, or null when it has none stored. One PasswordSafe access set. */
    fun password(profile: SftpServerProfile): String? = SecretsResolver.passwordFor(profile, passwordLookup)

    /** The live secret for a connection, or null when the profile has none stored. */
    fun password(connection: Connection): String? = password(connection.profile)

    fun hasConnections(): Boolean = store().read().isNotEmpty()

    /** Every grouping folder path the servers mention, each ancestor included, alphabetically. */
    fun folders(): List<String> =
        store().read().map { it.folder }.filter { it.isNotBlank() }.flatMap { segmentsOf(it) }.distinct().sorted()

    /** True when [profile] is already in the list: same id (re-import) or the same endpoint. */
    fun isImported(profile: SftpServerProfile): Boolean =
        store().read().any { it.id == profile.id || sameEndpoint(it, profile) }

    /**
     * Adds or replaces [profile]. A null [password] leaves the stored secret alone (an edit that did
     * not touch the password field); an empty one removes it.
     */
    fun save(profile: SftpServerProfile, password: String? = null): SftpServerProfile {
        val owned = profile.copy(secretKey = SecretsResolver.browserKey(profile.id))
        val servers = store().read().toMutableList()
        val index = servers.indexOfFirst { it.id == owned.id }
        if (index >= 0) servers[index] = owned else servers.add(owned)
        store().write(servers)
        if (password != null) SecretsResolver.setPasswordFor(owned, password, passwordWriter)
        publishChanged()
        return owned
    }

    /** Removes a server and always forgets the secrets this plugin owns; other plugins' keys survive. */
    fun remove(connectionId: String): Boolean {
        val servers = store().read()
        val removed = servers.filter { it.id == connectionId }
        if (removed.isEmpty()) return false
        store().write(servers.filter { it.id != connectionId })
        removed.forEach { SecretsResolver.forgetBrowserSecrets(it, passwordWriter) }
        connectionForgotten(connectionId)
        publishChanged()
        return true
    }

    /**
     * Copies [candidates] (uploader profiles) into this plugin's list, one time: each row becomes an
     * owned server, its password copied into this plugin's PasswordSafe key when one is available.
     * Afterwards the two configurations are independent.
     */
    fun importFrom(candidates: List<SftpServerProfile>): ImportSummary {
        val servers = store().read().toMutableList()
        val imported = mutableListOf<String>()
        val alreadyPresent = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        var secretsCopied = 0

        for (candidate in candidates) {
            if (candidate.id.isBlank()) {
                skipped.add("${candidate.name}: no profile id to import")
                continue
            }
            if (!candidate.isConnectable) {
                skipped.add("${candidate.name}: host or username missing")
                continue
            }
            val owned = candidate.asOwnedServer()
            if (servers.any { it.id == owned.id || sameEndpoint(it, owned) }) {
                alreadyPresent.add(candidate.name)
                continue
            }
            val secret = SecretsResolver.passwordFor(candidate, passwordLookup)
            servers.add(owned)
            if (!secret.isNullOrEmpty()) {
                SecretsResolver.setPasswordFor(owned, secret, passwordWriter)
                secretsCopied++
            }
            imported.add(candidate.name)
        }

        if (imported.isNotEmpty()) {
            store().write(servers)
            publishChanged()
        }
        return ImportSummary(imported, alreadyPresent, skipped, secretsCopied)
    }

    /** The uploader profile turned into a row of this plugin's own list. */
    private fun SftpServerProfile.asOwnedServer(): SftpServerProfile = copy(
        credentialsId = "",
        secretKey = SecretsResolver.browserKey(id),
        importedFrom = secretKeys.firstOrNull(),
    )

    /** No-op outside a running IDE (plain unit tests): the list itself is what matters there. */
    private fun publishChanged() {
        val application = ApplicationManager.getApplication() ?: return
        application.messageBus.syncPublisher(CHANGED).connectionsChanged()
    }

    private fun segmentsOf(folderPath: String): List<String> {
        val segments = folderPath.split('/').filter { it.isNotBlank() }
        return segments.mapIndexed { index, _ -> segments.take(index + 1).joinToString("/") }
    }

    /** Implemented by the tool window; called on the thread that changed the list. */
    interface Listener {
        fun connectionsChanged()
    }

    companion object {
        /** Fired after the own list changed: the tool window rebuilds, caches are dropped. */
        val CHANGED: Topic<Listener> = Topic.create("SFTP Explorer connections changed", Listener::class.java)

        fun getInstance(): SftpConnectionRegistry = ApplicationManager.getApplication().getService(SftpConnectionRegistry::class.java)

        fun newConnectionId(): String = java.util.UUID.randomUUID().toString()

        fun sameEndpoint(a: SftpServerProfile, b: SftpServerProfile): Boolean =
            a.host == b.host && a.port == b.port && a.username == b.username
    }
}
