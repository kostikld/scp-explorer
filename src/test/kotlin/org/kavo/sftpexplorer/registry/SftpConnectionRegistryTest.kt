package org.kavo.sftpexplorer.registry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kavo.sftpexplorer.config.SecretsResolver
import org.kavo.sftpexplorer.config.ServerStore
import org.kavo.sftpexplorer.config.SftpServerProfile

/**
 * The registry serves this plugin's own list. The store and both PasswordSafe seams are injected, so
 * the test touches neither the platform nor a real options directory.
 */
class SftpConnectionRegistryTest {

    private class MemoryStore(initial: List<SftpServerProfile> = emptyList()) : ServerStore {
        var servers: List<SftpServerProfile> = initial
        override fun read(): List<SftpServerProfile> = servers
        override fun write(servers: List<SftpServerProfile>) {
            this.servers = servers
        }
    }

    private lateinit var store: MemoryStore
    private lateinit var secrets: MutableMap<String, String?>

    /**
     * Stored profiles are normalized the way [SftpConnectionRegistry.save] does it - an owned server
     * reads exactly one, plugin-local secret key - and each gets a password unless asked otherwise.
     */
    private fun registry(vararg profiles: SftpServerProfile, withSecrets: Boolean = true): SftpConnectionRegistry {
        val owned = profiles.map { it.copy(secretKey = SecretsResolver.browserKey(it.id)) }
        store = MemoryStore(owned)
        secrets = HashMap()
        if (withSecrets) owned.forEach { secrets[it.secretKeys.first()] = "pw" }
        return SftpConnectionRegistry().apply {
            store = this@SftpConnectionRegistryTest.store
            passwordLookup = { secrets[it] }
            passwordWriter = { key, value -> if (value.isNullOrEmpty()) secrets.remove(key) else secrets[key] = value }
            connectionForgotten = { }
        }
    }

    /** A secret that exists somewhere else in the PasswordSafe, e.g. the uploader's own entry. */
    private fun seedSecret(key: String, value: String?) {
        if (value == null) secrets.remove(key) else secrets[key] = value
    }

    private fun profile(
        id: String,
        name: String = id,
        host: String = "h-$id",
        port: Int = 22,
        username: String = "u",
        folder: String = "",
        credentialsId: String = "",
    ) = SftpServerProfile(id, name, folder, host, port, username, credentialsId, "/srv")

    // ------------------------------------------------------------------
    // Reading the own list
    // ------------------------------------------------------------------

    @Test
    fun `connections come from the plugin's own store`() {
        val registry = registry(profile("a", "Alpha"), profile("b", "Beta"))

        assertEquals(listOf("a", "b"), registry.connections().map { it.profile.id })
        assertTrue(registry.connections().all { it.hasPassword })
        assertTrue(registry.hasConnections())
    }

    @Test
    fun `no store content is an empty list, not an error`() {
        val registry = registry()
        assertEquals(emptyList<Connection>(), registry.connections())
        assertFalse(registry.hasConnections())
    }

    @Test
    fun `hasPassword follows the live secret without any reload`() {
        val registry = registry(profile("a"))
        assertTrue(registry.connection("a")!!.hasPassword)

        secrets.remove(SecretsResolver.browserKey("a"))
        assertFalse(registry.connection("a")!!.hasPassword)
        assertNull(registry.password(registry.connection("a")!!))
    }

    @Test
    fun `unknown connection ids are null`() {
        val registry = registry(profile("a"))
        assertNull(registry.connection("nope"))
    }

    @Test
    fun `folders expose the grouping names`() {
        val registry = registry(profile("a", folder = "PROD"), profile("b", folder = "CI/build"), profile("c"))
        assertEquals(listOf("CI", "CI/build", "PROD"), registry.folders())
    }

    // ------------------------------------------------------------------
    // Add / edit / remove
    // ------------------------------------------------------------------

    @Test
    fun `save adds a server that owns its secret key`() {
        val registry = registry()
        val saved = registry.save(profile("new", credentialsId = "c-1"), "s3cret")

        assertEquals(listOf("new"), store.servers.map { it.id })
        assertEquals(listOf(SecretsResolver.browserKey("new")), saved.secretKeys)
        assertEquals("s3cret", secrets[SecretsResolver.browserKey("new")])
        assertEquals("s3cret", registry.password(registry.connection("new")!!))
    }

    @Test
    fun `editing without typing a password keeps the stored one`() {
        val registry = registry(profile("a", name = "Old"))
        registry.save(registry.connection("a")!!.profile.copy(name = "Renamed"), null)

        assertEquals("Renamed", registry.connection("a")!!.profile.name)
        assertEquals("pw", secrets[SecretsResolver.browserKey("a")])
    }

    @Test
    fun `an empty password removes the stored secret`() {
        val registry = registry(profile("a"))
        registry.save(registry.connection("a")!!.profile, "")

        assertFalse(secrets.containsKey(SecretsResolver.browserKey("a")))
        assertFalse(registry.connection("a")!!.hasPassword)
    }

    @Test
    fun `save replaces the row with the same id instead of duplicating it`() {
        val registry = registry(profile("a"), profile("b"))
        registry.save(profile("a", name = "Renamed"))

        assertEquals(listOf("a", "b"), store.servers.map { it.id })
        assertEquals("Renamed", registry.connection("a")!!.profile.name)
    }

    @Test
    fun `remove drops the row and forgets only this plugin's secret`() {
        val registry = registry(profile("a", credentialsId = "c-1"))
        seedSecret(SecretsResolver.credentialsKey("c-1"), "pw")

        assertTrue(registry.remove("a"))

        assertEquals(emptyList<SftpServerProfile>(), store.servers)
        assertFalse("the browser's own secret must go", secrets.containsKey(SecretsResolver.browserKey("a")))
        assertTrue("an uploader key belongs to the other plugin", secrets.containsKey(SecretsResolver.credentialsKey("c-1")))
        assertFalse(registry.remove("a"))
    }

    // ------------------------------------------------------------------
    // One-shot import of the uploader's profiles
    // ------------------------------------------------------------------

    /** An uploader profile as the parser produces it: its keys are the uploader's. */
    private fun uploaderProfile(id: String, name: String, credentialsId: String = "") =
        profile(id, name, credentialsId = credentialsId)

    @Test
    fun `import copies a profile and its password into an owned row`() {
        val registry = registry()
        seedSecret(SecretsResolver.credentialsKey("c-1"), "pw")
        val candidate = uploaderProfile("u-1", "prod", credentialsId = "c-1")

        val summary = registry.importFrom(listOf(candidate))

        assertEquals(listOf("prod"), summary.imported)
        assertEquals(1, summary.secretsCopied)
        val imported = registry.connection("u-1")!!.profile
        assertEquals(listOf(SecretsResolver.browserKey("u-1")), imported.secretKeys)
        assertEquals(SecretsResolver.credentialsKey("c-1"), imported.importedFrom)
        assertEquals("pw", secrets[SecretsResolver.browserKey("u-1")])
        assertTrue("the uploader's own key is left in place", secrets.containsKey(SecretsResolver.credentialsKey("c-1")))
    }

    @Test
    fun `importing twice changes nothing`() {
        val registry = registry()
        seedSecret(SecretsResolver.profileKey("u-1"), "pw")
        val candidate = uploaderProfile("u-1", "prod")

        registry.importFrom(listOf(candidate))
        val second = registry.importFrom(listOf(candidate))

        assertEquals(emptyList<String>(), second.imported)
        assertEquals(listOf("prod"), second.alreadyPresent)
        assertEquals(1, store.servers.size)
    }

    @Test
    fun `import recognises the same endpoint under another id`() {
        val registry = registry(profile("local-copy", name = "Already there", host = "shared-host"))
        val summary = registry.importFrom(listOf(profile("u-2", name = "prod", host = "shared-host")))

        assertEquals(emptyList<String>(), summary.imported)
        assertEquals(listOf("prod"), summary.alreadyPresent)
    }

    @Test
    fun `import keeps a server whose uploader profile has no secret`() {
        val registry = registry(withSecrets = false)
        val summary = registry.importFrom(listOf(uploaderProfile("u-1", "prod")))

        assertEquals(listOf("prod"), summary.imported)
        assertEquals(0, summary.secretsCopied)
        assertFalse(registry.connection("u-1")!!.hasPassword)
    }

    @Test
    fun `import reports profiles it cannot use`() {
        val registry = registry()
        val summary = registry.importFrom(
            listOf(
                profile("no-id", host = "").copy(id = ""),
                profile("no-host", host = "", username = ""),
            ),
        )

        assertEquals(emptyList<String>(), summary.imported)
        assertEquals(2, summary.skipped.size)
        assertTrue(summary.skipped.any { it.contains("host or username") })
    }

    @Test
    fun `isImported matches by id or endpoint`() {
        val registry = registry(profile("a", host = "h1", port = 22))

        assertTrue(registry.isImported(profile("a", host = "elsewhere")))
        assertTrue(registry.isImported(profile("other", host = "h1", port = 22)))
        assertFalse(registry.isImported(profile("other", host = "h2", port = 22)))
        assertFalse(registry.isImported(profile("other", host = "h1", port = 2222)))
    }
}
