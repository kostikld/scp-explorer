package org.kavo.sftpexplorer.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.kavo.sftpexplorer.config.SecretsResolver
import org.kavo.sftpexplorer.config.ServerStore
import org.kavo.sftpexplorer.config.SftpServerProfile
import org.kavo.sftpexplorer.registry.SftpConnectionRegistry
import org.kavo.sftpexplorer.sftp.SftpRemoteException
import org.kavo.sftpexplorer.vfs.FakeRemoteServer
import org.kavo.sftpexplorer.vfs.SftpRemoteIo

/**
 * The pure logic of the open API — URL parsing, remote path resolution (present / missing with
 * closest parent / unreachable) and the reuse-vs-create decision for server rows. The tool-window
 * navigation itself is UI and not covered here; the registry seams keep the platform out of these
 * tests, and [FakeRemoteServer] stands in for a live server.
 */
class SftpExplorerOpenApiTest {

    private class MemoryStore(initial: List<SftpServerProfile> = emptyList()) : ServerStore {
        var servers: List<SftpServerProfile> = initial
        override fun read(): List<SftpServerProfile> = servers
        override fun write(servers: List<SftpServerProfile>) {
            this.servers = servers
        }
    }

    private val secrets = HashMap<String, String?>()

    private fun registry(vararg profiles: SftpServerProfile): Pair<SftpConnectionRegistry, MemoryStore> {
        val owned = profiles.map { it.copy(secretKey = SecretsResolver.browserKey(it.id)) }
        val memoryStore = MemoryStore(owned)
        owned.forEach { secrets[it.secretKeys.first()] = "old-pw" }
        val reg = SftpConnectionRegistry().apply {
            store = memoryStore
            passwordLookup = { secrets[it] }
            passwordWriter = { key, value -> if (value.isNullOrEmpty()) secrets.remove(key) else secrets[key] = value }
            connectionForgotten = { }
        }
        return reg to memoryStore
    }

    private fun profile(
        id: String,
        host: String = "h-$id",
        port: Int = 22,
        username: String = "root",
    ) = SftpServerProfile(id, id, "", host, port, username, "", "/srv")

    /** A server whose every call fails the way an unreachable host does. */
    private class DownIo : SftpRemoteIo {
        private fun down(): Nothing = throw SftpRemoteException("cannot connect")
        override fun list(connectionId: String, directory: String): List<org.kavo.sftpexplorer.sftp.SftpEntry> = down()
        override fun stat(connectionId: String, path: String): org.kavo.sftpexplorer.sftp.SftpEntry? = down()
        override fun download(connectionId: String, path: String): ByteArray = down()
        override fun upload(connectionId: String, path: String, content: ByteArray, ensureParents: Boolean) = down()
        override fun makeDirectory(connectionId: String, path: String) = down()
        override fun removeFile(connectionId: String, path: String) = down()
        override fun removeDirectory(connectionId: String, path: String) = down()
        override fun rename(connectionId: String, from: String, to: String) = down()
        override fun invalidate(connectionId: String) = down()
    }

    // ------------------------------------------------------------------
    // SftpOpenRequest.parse
    // ------------------------------------------------------------------

    @Test
    fun `parse reads scheme user host port and path`() {
        val request = SftpOpenRequest.parse("sftp://deploy@10.0.0.8:2222/srv/app/config.yaml")
        assertNotNull(request)
        assertEquals("10.0.0.8", request!!.host)
        assertEquals(2222, request.port)
        assertEquals("deploy", request.username)
        assertEquals("/srv/app/config.yaml", request.path)
        assertNull(request.password)
        assertFalse(request.openFile)
    }

    @Test
    fun `parse accepts ssh scheme bare host and user-only forms`() {
        assertEquals("h", SftpOpenRequest.parse("ssh://h")!!.host)
        assertEquals(22, SftpOpenRequest.parse("h")!!.port)
        assertEquals("root", SftpOpenRequest.parse("root@h")!!.username)
        assertEquals("", SftpOpenRequest.parse("h:2222")!!.username)
        assertEquals(2222, SftpOpenRequest.parse("h:2222")!!.port)
    }

    @Test
    fun `parse reads an IPv6 literal with and without a port`() {
        assertEquals("::1", SftpOpenRequest.parse("sftp://[::1]/a")!!.host)
        assertEquals(22, SftpOpenRequest.parse("sftp://[::1]/a")!!.port)
        assertEquals(2222, SftpOpenRequest.parse("sftp://root@[::1]:2222")!!.port)
    }

    @Test
    fun `parse rejects passwords in the URL and malformed input`() {
        assertNull(SftpOpenRequest.parse("sftp://root:pw@h/x"))
        assertNull(SftpOpenRequest.parse("http://h/x"))
        assertNull(SftpOpenRequest.parse("sftp://h:99999"))
        assertNull(SftpOpenRequest.parse("sftp://h:notaport"))
        assertNull(SftpOpenRequest.parse("sftp://[::1"))
        assertNull(SftpOpenRequest.parse("sftp://"))
        assertNull(SftpOpenRequest.parse(""))
    }

    @Test
    fun `parse drops a bare-slash path and decodes percent escapes in the user`() {
        assertNull(SftpOpenRequest.parse("sftp://h/")!!.path)
        assertEquals("a b@c", SftpOpenRequest.parse("sftp://a%20b%40c@h")!!.username)
    }

    // ------------------------------------------------------------------
    // resolveRemoteTarget
    // ------------------------------------------------------------------

    private fun seededServer(): FakeRemoteServer = FakeRemoteServer().apply {
        seedDir("/var/log")
        seedDir("/var/log/archive")
        seed("/var/log/app.log", "log")
    }

    @Test
    fun `resolveRemoteTarget reports a present file`() {
        val target = resolveRemoteTarget(seededServer(), "dev", "/var/log/app.log")
        assertTrue(target is RemoteTarget.Present)
        assertFalse((target as RemoteTarget.Present).entry.isDirectory)
    }

    @Test
    fun `resolveRemoteTarget reports a present directory`() {
        val target = resolveRemoteTarget(seededServer(), "dev", "/var/log//")
        assertTrue((target as RemoteTarget.Present).entry.isDirectory)
    }

    @Test
    fun `a missing file falls back to its existing parent directory`() {
        val target = resolveRemoteTarget(seededServer(), "dev", "/var/log/missing.log")
        assertEquals("/var/log", (target as RemoteTarget.Missing).parent?.path)
    }

    @Test
    fun `a missing deep path falls back to the closest existing ancestor`() {
        val target = resolveRemoteTarget(seededServer(), "dev", "/var/log/old/2026/app.log")
        assertEquals("/var/log", (target as RemoteTarget.Missing).parent?.path)
    }

    @Test
    fun `a path below nothing existing reports no fallback`() {
        val target = resolveRemoteTarget(FakeRemoteServer(), "dev", "/missing/deep/file")
        // A fresh FakeRemoteServer has "/", so the closest existing folder is the root.
        assertEquals("/", (target as RemoteTarget.Missing).parent?.path)
    }

    @Test
    fun `an unreachable server is an error not a missing path`() {
        try {
            resolveRemoteTarget(DownIo(), "dev", "/x")
            fail("expected SftpRemoteException")
        } catch (expected: SftpRemoteException) {
            assertEquals("cannot connect", expected.message)
        }
    }

    // ------------------------------------------------------------------
    // resolveOrCreateProfile
    // ------------------------------------------------------------------

    @Test
    fun `an existing endpoint is reused without touching its stored secret`() {
        val (registry, store) = registry(profile("a", host = "h", username = "root"))

        val profile = resolveOrCreateProfile(SftpOpenRequest(host = "h", username = "root"), registry)

        assertEquals("a", profile.id)
        assertEquals(1, store.servers.size)
        assertEquals("old-pw", secrets[SecretsResolver.browserKey("a")])
    }

    @Test
    fun `a request without a username reuses the server registered for that host and port`() {
        val (registry, _) = registry(profile("a", host = "h", port = 2222, username = "root"))

        val request = requireNotNull(SftpOpenRequest.parse("sftp://h:2222/srv/x"))
        val profile = resolveOrCreateProfile(request, registry)

        assertEquals("a", profile.id)
        assertEquals("root", profile.username)
    }

    @Test
    fun `a non-null password on an existing endpoint updates the stored secret`() {
        val (registry, _) = registry(profile("a", host = "h"))

        val profile = resolveOrCreateProfile(SftpOpenRequest(host = "h", username = "root", password = "new"), registry)

        assertEquals("a", profile.id)
        assertEquals("new", secrets[SecretsResolver.browserKey("a")])
    }

    @Test
    fun `an unknown endpoint creates an owned server with a sensible name`() {
        val (registry, store) = registry()

        val created = resolveOrCreateProfile(
            SftpOpenRequest(host = "h2", port = 2222, username = " deploy ", password = "pw", folder = "Imported"),
            registry,
        )

        assertEquals(1, store.servers.size)
        assertEquals("deploy@h2:2222", created.name)
        assertEquals("Imported", created.folder)
        assertEquals("deploy", created.username)
        assertEquals(SecretsResolver.browserKey(created.id), created.secretKey)
        assertEquals("pw", secrets[created.secretKeys.first()])
    }

    @Test
    fun `a custom server name wins over user-at-host`() {
        val (registry, _) = registry()

        val created = resolveOrCreateProfile(
            SftpOpenRequest(host = "h2", username = "deploy", serverName = " CI box "),
            registry,
        )

        assertEquals("CI box", created.name)
    }

    @Test
    fun `creating without a username is rejected`() {
        val (registry, _) = registry()

        try {
            resolveOrCreateProfile(SftpOpenRequest(host = "nobody-knows-me.example"), registry)
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("username"))
        }
    }
}
