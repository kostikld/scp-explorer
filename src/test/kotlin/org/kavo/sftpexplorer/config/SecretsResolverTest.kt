package org.kavo.sftpexplorer.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The key formats must stay byte-identical to the uploader's PasswordStore, or secrets break. */
class SecretsResolverTest {

    private val profile = SftpServerProfile(
        id = "p-1", name = "P", folder = "", host = "h", port = 22,
        username = "u", credentialsId = "c-9", sshDir = "",
    )

    @Test
    fun `mirrors the uploader key prefixes`() {
        assertEquals("org.kavo.uploader.creds.c-9", SecretsResolver.credentialsKey("c-9"))
        assertEquals("org.kavo.uploader.sftp.p-1", SecretsResolver.profileKey("p-1"))
    }

    @Test
    fun `profile with a credentials entry reads that entry first`() {
        val lookups = mutableMapOf(
            "org.kavo.uploader.creds.c-9" to "entry-secret",
            "org.kavo.uploader.sftp.p-1" to "own-secret",
        )
        assertEquals("entry-secret", SecretsResolver.passwordFor(profile) { lookups[it] })
    }

    @Test
    fun `falls back to the profile secret when the entry has none`() {
        val lookups = mapOf("org.kavo.uploader.sftp.p-1" to "own-secret")
        assertEquals("own-secret", SecretsResolver.passwordFor(profile) { lookups[it] })
    }

    @Test
    fun `profile without an entry id reads only its own key`() {
        var seen = emptyList<String>()
        val own = profile.copy(credentialsId = "")
        val password = SecretsResolver.passwordFor(own) { key -> seen += key; if (key.endsWith("p-1")) "s" else null }
        assertEquals("s", password)
        assertEquals(listOf("org.kavo.uploader.sftp.p-1"), seen)
    }

    @Test
    fun `no secret anywhere yields null`() {
        assertNull(SecretsResolver.passwordFor(profile) { null })
    }

    // ------------------------------------------------------------------
    // This plugin's own namespace
    // ------------------------------------------------------------------

    @Test
    fun `browser keys are namespaced apart from the uploader's`() {
        assertEquals("org.kavo.sftpbrowser.sftp.p-1", SecretsResolver.browserKey("p-1"))
        assertTrue(SecretsResolver.isBrowserKey(SecretsResolver.browserKey("p-1")))
        assertEquals(false, SecretsResolver.isBrowserKey(SecretsResolver.profileKey("p-1")))
    }

    @Test
    fun `uploader keys keep the shared-entry-first order`() {
        assertEquals(
            listOf("org.kavo.uploader.creds.c-9", "org.kavo.uploader.sftp.p-1"),
            SecretsResolver.uploaderKeysFor("c-9", "p-1"),
        )
        assertEquals(listOf("org.kavo.uploader.sftp.p-1"), SecretsResolver.uploaderKeysFor("", "p-1"))
    }

    @Test
    fun `an owned profile reads its own key only, never the uploader's`() {
        val owned = profile.copy(secretKey = SecretsResolver.browserKey("p-1"))
        val lookups = mapOf(
            SecretsResolver.browserKey("p-1") to "ours",
            SecretsResolver.credentialsKey("c-9") to "theirs",
        )

        assertEquals("ours", SecretsResolver.passwordFor(owned) { lookups[it] })
        assertEquals(listOf(SecretsResolver.browserKey("p-1")), owned.secretKeys)
    }

    @Test
    fun `a copied secret goes to the own key`() {
        val written = mutableListOf<Pair<String, String?>>()
        val owned = profile.copy(secretKey = SecretsResolver.browserKey("p-1"))

        SecretsResolver.setPasswordFor(owned, "copied") { key, value -> written += key to value }

        assertEquals(listOf(SecretsResolver.browserKey("p-1") to "copied"), written)
    }

    @Test
    fun `writing an empty secret clears the own key`() {
        val written = mutableListOf<Pair<String, String?>>()
        val owned = profile.copy(secretKey = SecretsResolver.browserKey("p-1"))

        SecretsResolver.setPasswordFor(owned, "") { key, value -> written += key to value }

        assertEquals(listOf(SecretsResolver.browserKey("p-1") to null), written)
    }

    @Test
    fun `secrets of profiles this plugin does not own are never written`() {
        val written = mutableListOf<Pair<String, String?>>()

        SecretsResolver.setPasswordFor(profile, "nope") { key, value -> written += key to value }

        assertEquals(emptyList<Pair<String, String?>>(), written)
    }

    @Test
    fun `forgetting drops the own keys and keeps foreign ones`() {
        val written = mutableListOf<String>()
        val owned = profile.copy(
            credentialsId = "",
            secretKey = SecretsResolver.browserKey("p-1"),
            importedFrom = SecretsResolver.profileKey("p-1"),
        )

        SecretsResolver.forgetBrowserSecrets(owned) { key, value ->
            if (value == null) written += key
        }

        assertEquals(listOf(SecretsResolver.browserKey("p-1")), written)
    }
}
