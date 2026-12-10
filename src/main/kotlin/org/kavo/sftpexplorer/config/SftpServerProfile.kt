package org.kavo.sftpexplorer.config

/**
 * One SFTP server as this plugin sees it. The same type serves both sources: the browser's own list
 * (`options/sftpBrowserServers.xml`) and profiles read from the SFTP Uploader for a one-off import.
 *
 * [secretKeys] is the plugin's whole coupling to the PasswordSafe: the keys are tried in order and
 * the first non-empty value authenticates the server. A server of this plugin names its own key
 * ([secretKey]); one parsed from the SFTP Uploader leaves it null and falls back to the uploader's
 * key layout - so uninstalling or clearing the uploader's config never takes a connection down.
 */
data class SftpServerProfile(
    val id: String,
    val name: String,
    /** Grouping folder in the tree; blank means "at the top level". */
    val folder: String,
    val host: String,
    val port: Int,
    val username: String,
    /** Reference to a shared uploader credentials entry; empty means the profile keeps its secret. */
    val credentialsId: String,
    /** Remote folder shown under this connection; blank means "/". */
    val sshDir: String,
    /** This plugin's own PasswordSafe key; null means the profile came from the uploader. */
    val secretKey: String? = null,
    /** The uploader key a secret was copied from on import; null for locally created servers. */
    val importedFrom: String? = null,
) {
    /** The keys to try, in order. Derived, so `copy()` cannot leave a stale key list behind. */
    val secretKeys: List<String>
        get() = secretKey?.let { listOf(it) } ?: SecretsResolver.uploaderKeysFor(credentialsId, id)

    /** True for the two fields every remote operation needs. */
    val isConnectable: Boolean get() = host.isNotBlank() && username.isNotBlank()
}

/**
 * The parsed and filtered view of the uploader's configuration: SFTP profiles only, the `local`
 * profile skipped, plus the folder names used for tree grouping.
 */
data class UploaderConfig(
    val servers: List<SftpServerProfile> = emptyList(),
    val folders: List<String> = emptyList(),
    /** Human-readable notes about profiles and entries the parser could not use. */
    val ignored: List<String> = emptyList(),
)
