package org.kavo.sftpexplorer.sftp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.utility.DockerImageName
import java.io.File

/**
 * Integration test of [SftpClientService] against a real sshd in a container
 * (root:pass on port 22, `StrictHostKeyChecking=no` — the same posture as production).
 *
 * Not part of the default build: run `./gradlew integrationTest` with Docker/Podman up.
 * Image selection mirrors the uploader project: reuse local `-PsshImage` candidates, otherwise
 * build from `-PsshDockerfile`.
 */
class SftpClientContainerTest {

    private var container: GenericContainer<*>? = null
    private var host = "localhost"
    private var sshPort = 22
    private val service = SftpClientService()

    private val address get() = SftpAddress("itest", host, sshPort, "root")
    private val password = "pass"

    @Before
    fun setUp() {
        startContainer()
    }

    @After
    fun tearDown() {
        service.invalidate(address.id)
        container?.stop()
    }

    // ------------------------------------------------------------------

    @Test
    fun `testConnection runs pwd against the server`() {
        service.testConnection(address, password)
    }

    @Test
    fun `upload then download round-trips bytes including parents`() {
        val payload = (0..255).map { it.toByte() }.toByteArray()
        service.upload(address, password, "/itest/deep/dir/data.bin", payload)

        val downloaded = service.download(address, password, "/itest/deep/dir/data.bin")
        assertArrayEquals(payload, downloaded)

        val entry = service.stat(address, password, "/itest/deep/dir/data.bin")
        assertNotNull("stat must see the uploaded file", entry)
        assertEquals("data.bin", entry!!.name)
        assertEquals(payload.size.toLong(), entry.size)
        assertFalse(entry.isDirectory)
    }

    @Test
    fun `list reports directories first with sizes and mtimes`() {
        service.upload(address, password, "/itest/b.txt", "small".toByteArray())
        service.upload(address, password, "/itest/a.txt", "loooooooong content".toByteArray())
        service.makeDirectory(address, password, "/itest/zdir")

        val entries = service.list(address, password, "/itest")
        assertEquals(listOf("a.txt", "b.txt", "zdir"), entries.map { it.name }.sorted())
        assertEquals("zdir", entries.first().name) // directories first

        val a = entries.first { it.name == "a.txt" }
        assertEquals("/itest/a.txt", a.path)
        assertEquals(19L, a.size)
        assertTrue("mtime must be plausible", a.lastModified > System.currentTimeMillis() - 60_000)

        val dir = entries.first { it.name == "zdir" }
        assertTrue(dir.isDirectory)
    }

    @Test
    fun `stat of a missing path is null, download throws`() {
        assertNull(service.stat(address, password, "/itest/missing.txt"))
        try {
            service.download(address, password, "/itest/missing.txt")
            fail("expected SftpRemoteException")
        } catch (expected: SftpRemoteException) {
            // correct
        }
    }

    @Test
    fun `rename then read at the new location`() {
        service.upload(address, password, "/itest/old.txt", "content".toByteArray())
        service.rename(address, password, "/itest/old.txt", "/itest/new.txt")

        assertNull(service.stat(address, password, "/itest/old.txt"))
        assertEquals("content", service.download(address, password, "/itest/new.txt").decodeToString())
    }

    @Test
    fun `remove file and empty directory, non-empty directory is refused`() {
        service.upload(address, password, "/itest/rm/x.txt", "x".toByteArray())
        service.removeFile(address, password, "/itest/rm/x.txt")
        assertNull(service.stat(address, password, "/itest/rm/x.txt"))

        service.removeDirectory(address, password, "/itest/rm") // empty now
        assertNull(service.stat(address, password, "/itest/rm"))

        service.upload(address, password, "/itest/full/y.txt", "y".toByteArray())
        try {
            service.removeDirectory(address, password, "/itest/full")
            fail("removing a non-empty directory must fail")
        } catch (expected: SftpRemoteException) {
            // correct
        }
    }

    @Test
    fun `cancel hook aborts the transfer and keeps the session usable`() {
        service.upload(address, password, "/itest/big.bin", ByteArray(512 * 1024))

        var canceled = false
        try {
            service.download(address, password, "/itest/big.bin", checkCanceled = {
                if (!canceled) { canceled = true; throw IllegalStateException("cancel requested") }
            })
            fail("expected the cancel hook to abort the download")
        } catch (expected: IllegalStateException) {
            // the hook aborts mid-stream
        }

        // The pooled session survives a caller-side cancellation.
        assertEquals("small", run {
            service.upload(address, password, "/itest/after.txt", "small".toByteArray())
            service.download(address, password, "/itest/after.txt").decodeToString()
        })
    }

    @Test
    fun `invalidate forces a reconnect on the next call`() {
        service.testConnection(address, password)
        service.invalidate(address.id)
        service.testConnection(address, password)
    }

    @Test
    fun `wrong password surfaces a connection exception`() {
        try {
            service.testConnection(SftpAddress("bad", host, sshPort, "root"), "definitely-wrong")
            fail("expected SftpConnectionException")
        } catch (expected: SftpConnectionException) {
            assertTrue(expected.message!!.contains(host))
        }
    }

    // ------------------------------------------------------------------
    // Container plumbing (same pattern as the uploader's integration tests)
    // ------------------------------------------------------------------

    private fun startContainer() {
        val candidates = (System.getProperty("ssh.image") ?: "alpine_rsync_ssh:1.0,alpine_rsync_ssh:latest")
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }

        var lastError: Exception? = null
        candidates.forEach { reference ->
            try {
                launch(GenericContainer(DockerImageName.parse(reference)))
                return
            } catch (error: Exception) {
                lastError = error
            }
        }

        val dockerfile = System.getProperty("ssh.dockerfile")
        if (dockerfile.isNullOrBlank()) {
            throw IllegalStateException("No ssh image available and no ssh.dockerfile provided to build from", lastError)
        }
        launch(GenericContainer(ImageFromDockerfile().withDockerfile(File(dockerfile).toPath())))
    }

    private fun launch(container: GenericContainer<*>) {
        container.withExposedPorts(22).waitingFor(Wait.forListeningPort()).start()
        this.container = container
        host = container.host
        sshPort = container.getMappedPort(22)
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        assertEquals("byte length", expected.size, actual.size)
        for (i in expected.indices) assertEquals("byte at $i", expected[i], actual[i])
    }
}
