package org.kavo.sftpexplorer.config

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.ide.passwordSafe.PasswordSafe

/**
 * Reads and writes the secrets of SFTP servers in the shared application PasswordSafe.
 *
 * Two key namespaces live side by side:
 * - `org.kavo.uploader.*` mirrors `PasswordStore` of the SFTP Uploader plugin exactly (see its
 *   `src/main/kotlin/settings/SftpSettings.kt`), so a server imported from there can be read back:
 *   a profile pointing at a shared credentials entry stores its secret under `creds.<credentialsId>`,
 *   a profile that keeps credentials to itself under `sftp.<profileId>`;
 * - `org.kavo.sftpbrowser.sftp.*` is this plugin's own store, written when a server is added or
 *   edited here and the only one a locally created server ever reads.
 *
 * PasswordSafe is a single application-wide store both plugins can reach in the same IDE process, but
 * neither plugin writes into the other's namespace: the browser copies a secret once, on import.
 *
 * Secrets are resolved lazily, on demand - so a password changed in the settings dialog is picked up
 * without a reload.
 */
object SecretsResolver {

    const val CREDENTIALS_KEY_PREFIX = "org.kavo.uploader.creds."
    const val PROFILE_KEY_PREFIX = "org.kavo.uploader.sftp."
    const val BROWSER_KEY_PREFIX = "org.kavo.sftpbrowser.sftp."

    fun credentialsKey(credentialsId: String): String = CREDENTIALS_KEY_PREFIX + credentialsId

    fun profileKey(profileId: String): String = PROFILE_KEY_PREFIX + profileId

    /** The key this plugin stores a locally owned secret under. */
    fun browserKey(profileId: String): String = BROWSER_KEY_PREFIX + profileId

    fun isBrowserKey(key: String): Boolean = key.startsWith(BROWSER_KEY_PREFIX)

    /** The uploader's lookup order for a profile: the shared entry first, then the profile's own key. */
    fun uploaderKeysFor(credentialsId: String, profileId: String): List<String> =
        if (credentialsId.isEmpty()) listOf(profileKey(profileId))
        else listOf(credentialsKey(credentialsId), profileKey(profileId))

    /** The platform PasswordSafe, as a plain lookup function. */
    val passwordSafeLookup: (String) -> String? = { key ->
        PasswordSafe.instance.getPassword(CredentialAttributes(key))
    }

    /** The platform PasswordSafe as a writer; a null or empty value forgets the entry. */
    val passwordSafeWriter: (String, String?) -> Unit = { key, value ->
        val attributes = CredentialAttributes(key)
        if (value.isNullOrEmpty()) PasswordSafe.instance.set(attributes, null)
        else PasswordSafe.instance.set(attributes, Credentials(null, value))
    }

    /**
     * The secret a profile authenticates with: the first non-empty value among its [SftpServerProfile.secretKeys].
     */
    fun passwordFor(profile: SftpServerProfile, lookup: (String) -> String?): String? =
        profile.secretKeys.firstNotNullOfOrNull { key -> lookup(key)?.takeIf { it.isNotEmpty() } }

    fun passwordFor(profile: SftpServerProfile): String? = passwordFor(profile, passwordSafeLookup)

    /** Stores [password] under the profile's own key; an empty value removes the entry. Never writes a foreign key. */
    fun setPasswordFor(profile: SftpServerProfile, password: String?, write: (String, String?) -> Unit = passwordSafeWriter) {
        val key = profile.secretKey ?: return
        write(key, password?.takeIf { it.isNotEmpty() })
    }

    /** Forgets the secrets this plugin owns; keys of other plugins are deliberately left alone. */
    fun forgetBrowserSecrets(profile: SftpServerProfile, write: (String, String?) -> Unit = passwordSafeWriter) =
        profile.secretKeys.filter { isBrowserKey(it) }.forEach { write(it, null) }
}
